"""Compare an exported garden mesh to the block models selected by the pack."""
import argparse
import io
import json
import math
import struct
import subprocess
import tempfile
from functools import lru_cache
from itertools import product
from pathlib import Path
from zipfile import ZipFile

import numpy as np
from PIL import Image
from scipy.spatial import cKDTree

import branches as br
import check


def capture(jar, scene, pixels=None, *, whole=False, tints=None):
    # Read snapshots through the official loader so format changes
    # cannot silently shift the position or UV offsets.
    with tempfile.TemporaryDirectory() as folder:
        out = Path(folder) / "garden.bin"
        subprocess.run(["java", "-cp", str(jar), str(Path(__file__).with_name("TreeBake.java")),
                        str(scene), str(out), *([str(pixels)] if pixels else []),
                        *(["--all"] if whole else [])], check=True)
        faces, tags = [], []
        with out.open("rb") as f:
            dims = struct.unpack("<2i", f.read(8))
            while data := f.read(16):
                x, y, z, n = struct.unpack("<4i", data)
                q = np.fromfile(f, "<f4", n*25).reshape(n,25)
                v = q[:,:24].reshape(n,4,6)[:,:,:5].astype(np.float64)
                v[:,:,:3] += 16*np.array([x,y,z])
                faces.append(v)
                tags.append(q[:,24].copy().view("<u4"))
                if tints is not None:
                    tints.append(q.view("<u4")[:, 5:24:6].copy())
    if not faces:
        raise ValueError("No garden sections in capture")
    return np.concatenate(faces), dims, np.concatenate(tags)


def card_roots(faces, dims, size, tags, with_faces=False):
    # UV shrinkage protects atlas borders. The whole-UV fan cards are
    # unambiguous in this pack. Bark and floating fans use smaller crops.
    spans = np.ptp(faces[:,:,3:], axis=1)*dims
    ids = np.flatnonzero(np.all(np.abs(spans-size) < .02*size, axis=1))
    plates = faces[ids]
    # At 128 px the trunk also spans a complete 128 px tile. None
    # of its faces have the two short edges of a fan card.
    first = plates[:,1:,:3] - plates[:,0:1,:3]
    sides = np.sort(np.linalg.norm(first, axis=-1), axis=1)[:,:2]
    select = (sides[:,0] > .55) & (sides[:,1] < .76)
    plates, ids = plates[select], ids[select]
    if not len(plates):
        raise ValueError("No full-resolution leaf cards. Check the pack and detail pool.")
    # Both windings and repeated sections can describe the same card.
    vertices = np.rint(plates[:,:,:3]*4096).astype(np.int64)
    codes = (vertices[:,:,0]<<43) | (vertices[:,:,1]<<22) | vertices[:,:,2]
    _, first = np.unique(np.sort(codes, axis=1), axis=0, return_index=True)
    missing = np.count_nonzero((tags[ids] & 0x7ff) != 0x704)
    plates = plates[first]
    bottom = plates[:,:,4] > plates[:,:,4].mean(axis=1, keepdims=True)
    if not np.all(bottom.sum(axis=1) == 2):
        raise ValueError("A leaf edge has lost its UVs")
    pins = plates[:,:,:3][bottom].reshape(-1,2,3).mean(axis=1)
    if with_faces:
        return pins, ids[first]
    return pins, len(ids), int(missing)


def rotate(v, turns):
    v = np.array(v, dtype=float)
    for _ in range(turns):
        v[[0,2]] = 16-v[2],v[0]
    return v/16.


def corners(element, turns):
    for point in product(*zip(element["from"], element["to"])):
        v = np.array(point, dtype=float)
        if rotation := element.get("rotation"):
            axis = "xyz".index(rotation["axis"])
            i, j = (axis+1)%3, (axis+2)%3
            t = math.radians(rotation["angle"])
            v -= rotation["origin"]
            v[i],v[j] = v[i]*math.cos(t)-v[j]*math.sin(t), v[i]*math.sin(t)+v[j]*math.cos(t)
            v += rotation["origin"]
        yield rotate(v, turns)


def expected(pack, commands):
    @lru_cache(None)
    def read(path):
        return json.loads(pack.read(f"assets/{path}.json"))

    @lru_cache(None)
    def make(path, turns):
        rods, pins = [], []
        for obj in read("ginkgo/models/" + path)["elements"]:
            if len(obj["faces"]) >= 4:
                rods.extend(corners(obj, turns))
            else:
                pins.append(rotate(obj["rotation"]["origin"], turns))
        return np.array(rods), np.array(pins).reshape(-1,3)

    stocks = {s+"_leaves" for s in br.STOCK.values()} | set(br.STEMS)
    for line in commands:
        words = line.split()
        if len(words) != 5 or words[0] != "setblock":
            continue
        block, _, key = words[4].rstrip("]").partition("[")
        if block not in stocks:
            continue
        p = tuple(map(int, words[1:4]))
        states = read("minecraft/blockstates/" + block)["variants"][key]
        for state in [states] if isinstance(states, dict) else states:
            rods, pins = make(state["model"].split(":")[1], state.get("y", 0)//90)
            yield p, rods+p, pins+p


def verify(args):
    if not __debug__:
        raise RuntimeError("Run without -O to include the geometry assertions")
    with ZipFile(args.garden) as archive:
        path = "data/ginkgo/function/place/garden.mcfunction"
        commands = archive.read(path).decode().splitlines()[:-1]
        wood, sprays = check.verify_flow(commands)
    with ZipFile(args.pack) as pack:
        check.socket_test(pack)
        tex = Image.open(io.BytesIO(pack.read("assets/ginkgo/textures/block/gold.png")))
        candidates = list(expected(pack, commands))
    mesh, dims, tags = capture(args.jar, args.scene)
    pins, sheet_faces, unmarked = card_roots(mesh, dims, tex.width, tags)
    vertices = np.unique(mesh[:,:,:3].reshape(-1,3), axis=0)
    dist, _ = cKDTree(vertices).query(np.concatenate([r for _,r,_ in candidates]))
    delta, ids = cKDTree(pins).query(np.concatenate([q for _,_,q in candidates]))
    # The game chooses one rotation and tint variant per cell. Match
    # all rod corners and leaf anchors against the SAME variant.
    best = {}
    i = j = 0
    for p, rods, ends in candidates:
        rod = dist[i:i+len(rods)].max()
        pivot = delta[j:j+len(ends)].max(initial=0)
        err = max(rod,pivot)
        if p not in best or err < best[p][0]:
            best[p] = err, rod, pivot, ids[j:j+len(ends)], len(rods)//8, rods if len(ends) else None
        i += len(rods)
        j += len(ends)
    bad = [p for p, item in best.items() if item[0] > .0001]
    if bad:
        raise ValueError(f"No matching geometry for {len(bad)} cells, starting with {bad[:4]}")
    # Several differently oriented sprays share a pivot. Check the
    # multiplicities as well as the set of anchor locations.
    def population(points):
        return np.unique(np.rint(points*4096).astype('i'), axis=0, return_counts=True)

    matched = np.concatenate([t[3] for t in best.values()])
    reference, counts = population(pins[matched])
    observed, actual = population(pins)
    if not np.array_equal(observed, reference) or not np.array_equal(actual, counts):
        raise ValueError("Missing or extra leaf geometry")
    # Opaque faces of a sprig may share its acceleration structure,
    # but must retain a different scattering model from the blades.
    required = np.concatenate([t[5] for t in best.values() if t[5] is not None])
    shape = cKDTree(required)
    # Sodium may place the fully opaque faces in its solid layer.
    # Only credit solid quads whose four corners coincide with rods.
    # Never count an ordinary cutout or a leaf as an opaque support.
    material = tags & 0xff7fff
    solid = mesh[(material == 0) | (material == 0x200),:,:3]
    close = np.all((solid[:,0,:] >= required.min(0)-.0001)
                   & (solid[:,0,:] <= required.max(0)+.0001), axis=1)
    solid = solid[close]
    solid = solid[np.all(shape.query(solid, distance_upper_bound=.0001)[0] <= .0001, axis=1)]
    bark = np.concatenate([solid, mesh[material == 0x204,:,:3]])
    support_count = len(required) // 8 * 6
    if not args.geometry_only:
        if unmarked or len(bark) != support_count:
            raise ValueError(f"{unmarked}/{sheet_faces} unclassified leaf faces, "
                             f"{len(bark)}/{support_count} support faces")
        bark_vertices = bark.reshape(-1, 3)
        if (cKDTree(bark_vertices).query(required)[0].max() > .0001 or
                shape.query(bark_vertices)[0].max() > .0001):
            raise ValueError("Support materials do not follow the twig corners")
    return dict(rootedWood=wood, sprays=sprays, cards=len(pins), pivots=len(observed),
                sheetFaces=sheet_faces, unclassified=unmarked, supportFaces=len(bark), solidLayerFaces=len(solid),
                taggedSolids=int(np.sum(material == 0x200)),
                rods=sum(t[4] for t in best.values()), modeledCells=len(best),
                maxCornerError=float(max(t[1] for t in best.values())),
                maxPivotError=float(max(t[2] for t in best.values())))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for field in ("jar", "garden", "pack", "scene"):
        parser.add_argument(field, type=Path)
    parser.add_argument("--geometry-only", action="store_true",
                        help="Allow old captures with incomplete foliage material tags")
    print(json.dumps(verify(parser.parse_args()), indent=2))
