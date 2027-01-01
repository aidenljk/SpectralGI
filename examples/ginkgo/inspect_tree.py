"""Export one connected tree from the shaded branch view to an offline browser study."""
from __future__ import annotations

import argparse
import base64
import hashlib
import io
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from zipfile import ZipFile

import numpy as np
from PIL import Image
from scipy.spatial import cKDTree

import check
import canopy
import verify_capture as vc

# Local coordinates of the shoot touching the lantern-side arm. Use only the
# actual links in the saved commands to extend this selection to a whole tree.
FOCUS = (-1, 4, 2)
ROOT = (-6, 1, 1)


def world(p):
    x, y, z = p
    return 960 - z, 154 + y, 830 - x


def selection(commands):
    wood, leaves = check.rooted_layout(commands)

    def trail(p):
        q = leaves.get(p, p)
        links = []
        while wood[q]:
            if q in links or len(wood[q]) != 1:
                raise ValueError("Ambiguous or cyclic branch")
            links.append(q)
            q, = wood[q]
        return links, q

    if FOCUS not in leaves:
        raise ValueError("The foreground shoot was pruned")
    route, base = trail(FOCUS)
    if base != ROOT or len(route) < 4:
        raise ValueError("Use the original Evening Ginkgo layout, seed 37")
    branch = set(route[:-3])
    # Include siblings on the same arm and the connection to the trunk.
    groups = {}
    for p in [*leaves, *wood]:
        limb, base = trail(p)
        if base != ROOT or not limb:
            continue
        section = 0 if p in (FOCUS, route[0]) else 1 if p in route or branch.intersection(limb) else 2
        groups[world(p)] = section, p in leaves
    return groups, [list(world(p)) for p in route]


def model(pack, commands, cells, mesh, roots):
    # Match the game's random variants as a unit. The player can face a
    # different side of the same tree without selecting a new random model.
    verts = cKDTree(mesh[:, :, :3].reshape(-1, 3))
    pins = cKDTree(roots)
    chosen = {}
    for cell, rods, fans in vc.expected(pack, commands):
        if cell not in cells:
            continue
        error = max(verts.query(rods)[0].max(), pins.query(fans)[0].max(initial=0))
        if cell not in chosen or error < chosen[cell][0]:
            chosen[cell] = error, rods, fans
    if chosen.keys() != cells.keys() or max(v[0] for v in chosen.values()) > 1.e-4:
        raise ValueError("Capture does not include the complete foreground tree")
    return chosen


def faces(mesh, cells, chosen, roots, leaf_ids):
    # Each set of eight corners in vc.expected is a cartesian product
    # ordered by axis. Its six faces have one fixed coordinate each.
    indices = np.arange(8).reshape(2, 2, 2)
    sides = np.stack([np.take(indices, i, axis=a).flatten() for a in range(3) for i in range(2)])
    centres = cKDTree(mesh[:, :, :3].mean(1))
    result, visited, overlap = [], set(), 0.
    actual, expected = [], []
    pins = cKDTree(roots)
    counts = []
    for key, (region, leaf) in cells.items():
        _, corners, ends = chosen[key]
        rods = corners.reshape(-1, 8, 3)
        for quad in rods[:, sides].reshape(-1, 4, 3):
            candidates = centres.query_ball_point(quad.mean(0), 1.e-4)
            match = None
            for i in candidates:
                if i in visited:
                    continue
                dist = np.linalg.norm(quad[:, None, :] - mesh[i, None, :, :3], axis=-1)
                if len(set(dist.argmin(1))) == 4 and dist.min(1).max() < 1.e-4:
                    overlap = max(overlap, dist.min(1).max())
                    match = i
                    break
            if match is None:
                raise ValueError(f"Missing support in {key} at {quad.mean(0)}")
            visited.add(match)
            result.append((region, match, False))
        if not leaf:
            continue
        counts.append(region)
        if len(ends) != 11:
            raise ValueError("Unexpected number of blades")
        unique, multiplicities = np.unique(ends, axis=0, return_counts=True)
        for joint, count in zip(unique, multiplicities):
            ids = pins.query_ball_point(joint, 1.e-4)
            if len(ids) != count:
                raise ValueError(f"Missing or extra blade at {joint}")
            for i in ids:
                f = int(leaf_ids[i])
                if f in visited:
                    raise ValueError("A blade cannot belong to two joints")
                visited.add(f)
                result.append((region, f, True))
            if key == world(FOCUS):
                actual.append(roots[ids].mean(0))
                expected.append(int(count))
    if len(actual) != 4 or sum(expected) != 11:
        raise ValueError("Missing focus joints")
    return result, np.array(actual), expected, np.bincount(counts, minlength=3), float(overlap)


def rgba(src):
    return np.asarray(Image.open(io.BytesIO(src)).convert("RGBA"))


def encoded(data):
    return base64.b64encode(data).decode("ascii")


def check_reveal(mask):
    # For each threshold the visible pixels must be a single four-connected
    # component containing the bottom of the stem. A new island necessarily
    # includes a pixel with no strictly earlier neighbour, so skip other steps.
    from scipy.ndimage import label, minimum_filter

    order = np.where(mask[:, :, 0] > 0, 0, mask[:, :, 2])
    if order[-1, order.shape[1] // 2] != 0:
        raise ValueError("Stem misses the bottom UV pivot")
    earliest = minimum_filter(order, footprint=[[0, 1, 0], [1, 0, 1], [0, 1, 0]],
                              mode="constant", cval=255)
    for step in np.unique(order[(earliest >= order) & (order < 255)]):
        if label(order <= step)[1] != 1:
            raise ValueError(f"Detached blade in the inspection mask at step {step}/255")


def textures(pack):
    images, raw, cutaways = [], [], []
    for name in ("rind", "gold", "amber"):
        base = "assets/ginkgo/textures/block/" + name
        colour = pack.read(base + ".png")
        normal = pack.read(base + "_n.png")
        images.append([encoded(colour), encoded(normal)])
        raw.append(rgba(colour))
        if name != "rind":
            study = {}
            generated = canopy.spray(len(raw[-1]), name == "amber", anatomy=study)
            if not np.array_equal(generated[0], raw[-1]) or study["blades"] != 9:
                raise ValueError("The cutaway requires the matching nine-blade garden pack")
            mask = study["mask"]
            if not np.array_equal((mask[:, :, 0] > 0) | (mask[:, :, 2] < 255), raw[-1][:, :, 3] > 0):
                raise ValueError("Cutaway silhouette mismatch")
            check_reveal(mask)
            data = io.BytesIO()
            Image.fromarray(mask).save(data, format="PNG", compress_level=6)
            cutaways.append(encoded(data.getvalue()))
    return raw, images + [cutaways]


def surface(records, mesh, atlas, dims, tiles):
    order = sorted(records)
    quads = mesh[[r[1] for r in order]]
    pixel = quads[:, :, 3:] * dims
    regions = np.array([r[0] for r in order])
    is_leaf = np.array([r[2] for r in order])
    # These models anchor every wood UV rectangle at the tile origin.
    # Recover the full leaf extent even with the game's inset.
    size = np.where(is_leaf, len(tiles[1]), len(tiles[0]))
    corner = np.floor(pixel.min(1) + 1.e-3).astype('i')
    # The single rind tile has an inset proportional to each strip's
    # own width. The minimum over all strips recovers its common start.
    corner[~is_leaf] = corner[~is_leaf].min(0)
    corner[is_leaf] = np.rint((pixel.max(1)[is_leaf]+pixel.min(1)[is_leaf]-len(tiles[1]))*.5).astype('i')
    uv = (pixel-corner[:, None, :])/size[:, None, None]
    if uv.min() < -1.e-4 or uv.max() > 1.0001:
        raise ValueError("UVs outside the authored tile")
    tile_id = np.empty(len(order), dtype='i')
    for x, y in np.unique(corner, axis=0):
        match = [i for i, tile in enumerate(tiles)
                 if np.array_equal(atlas[y:y+len(tile), x:x+len(tile)], tile)]
        if len(match) != 1:
            raise ValueError(f"No exact atlas tile at {x},{y}")
        tile_id[np.all(corner == (x, y), axis=1)] = match[0]
    if not np.array_equal(is_leaf, tile_id > 0):
        raise ValueError("Stem and leaf materials were exchanged")
    return quads[:, :, :3], uv, tile_id, regions


def export(args):
    with ZipFile(args.garden) as archive:
        data = archive.read("data/ginkgo/function/place/garden.mcfunction")
        commands = data.decode().splitlines()[:-1]
    cells, route = selection(commands)
    with TemporaryDirectory() as tmp:
        f = Path(tmp) / "atlas.bin"
        mesh, dims, tags = vc.capture(args.jar, args.scene, f)
        atlas = np.fromfile(f, "u1").reshape(-1, dims[0], 4)
    with ZipFile(args.pack) as pack:
        check.socket_test(pack)
        tiles, images = textures(pack)
        roots, leaf_ids = vc.card_roots(mesh, dims, len(tiles[1]), tags, with_faces=True)
        chosen = model(pack, commands, cells, mesh, roots)
    records, joints, multiplicity, sprays, diff = faces(mesh, cells, chosen, roots, leaf_ids)
    positions, uv, tile, region = surface(records, mesh, atlas, dims, tiles)
    print("Tree", len(records), "quads,", sprays, "shoots by region, max rod error", diff)
    return positions, uv, tile, region, joints, multiplicity, sprays, images, route, diff


def study(args):
    positions, uv, tile, regions, joints, counts, sprays, images, route, error = export(args)
    base = np.array(world(ROOT)) + .5
    positions -= base
    layers = []
    for i in range(3):
        use = regions <= i
        points = positions[use].reshape(-1, 3)
        lower = points.min(0)
        upper = points.max(0)
        mid = (lower + upper)*.5
        cards = int(np.sum(tile[use] > 0))
        if cards != 11*int(sprays[:i+1].sum()):
            raise ValueError("Leaf count changed")
        layers.append(dict(count=int(use.sum()), cards=cards, center=mid.tolist(),
                           radius=float(np.linalg.norm(points-mid, axis=1).max())))
    # Positions are tree-local for floating point precision. Retain the
    # captured quad winding, UV inset and leaf midpoints throughout.
    layout = np.empty((*positions.shape[:2], 6), '<f4')
    layout[:, :, :3] = positions
    layout[:, :, 3:5] = uv
    layout[:, :, 5] = tile[:, None]
    # An isolated card has its own rigid frame. Use the normal and bottom
    # UV midpoint of the real face with the clearest attachment to the tip.
    sprig = np.flatnonzero((regions == 0) & (tile == 1))
    index = int(sprig[np.argmax([positions[i, :, 1].mean() for i in sprig])])
    q = positions[index]
    s = uv[index]
    centre = q.mean(0)

    def axis(k):
        return q[s[:, k] > .5].mean(0) - q[s[:, k] < .5].mean(0)

    x, y = axis(0), -axis(1)
    x /= np.linalg.norm(x)
    y -= x*np.dot(x, y)
    y /= np.linalg.norm(y)
    basis = np.column_stack((x, y, np.cross(x, y)))
    card = dict(center=centre.tolist(), radius=float(np.linalg.norm(q-centre, axis=-1).max()),
                origin=q[s[:, 1] > .5].mean(0).tolist(), count=1, cards=1, offset=index,
                basis=basis.T.reshape(-1).tolist())
    return dict(layers=layers, card=card, root=base.tolist(), pins=(joints-base).tolist(), multiplicity=counts,
                route=route, maxCornerError=error, images=images, quads=encoded(layout.tobytes()),
                spec="ginkgo/1", sceneHash=hashlib.sha256(args.scene.read_bytes()).hexdigest())


def main():
    if not __debug__:
        raise RuntimeError("Run without -O for the model checks")
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("jar", "garden", "pack", "scene", "output"):
        parser.add_argument(arg, type=Path)
    args = parser.parse_args()
    data = study(args)
    template = Path(__file__).with_name("branch.html.in").read_text(encoding="utf-8")
    if template.count("__MODEL__") != 1:
        raise ValueError("Expected exactly one tree")
    with args.output.open('x', encoding="utf-8", newline="\n") as output:
        output.write(template.replace("__MODEL__", json.dumps(data, allow_nan=False, separators=(',', ':'))))
    print("Wrote", args.output, args.output.stat().st_size, "bytes")


if __name__ == "__main__":
    main()
