"""Verify both standalone packs. Run from this folder with python check.py."""
import io
import json
from math import prod
from pathlib import Path
import tempfile
from zipfile import ZipFile

import numpy as np
from PIL import Image, ImageDraw

from branches import BOLE, TAPER, NEIGHBOURS, DIRECTIONS, STEMS, STOCK, WIDTHS, parent, plus, address, shape

import canopy
import garden


def verify_flow(commands):
    wood, leaves = rooted_layout(commands)
    return len(wood), len(leaves)


def rooted_layout(commands):
    # Replay the actual final writes. This catches an otherwise connected
    # tree losing its trunk to a later canopy fill or scene prop.
    from itertools import product

    wood = {}
    cells = {}
    leaves = {}
    variants = {stock + "_leaves": inlet for inlet, stock in STOCK.items()}
    limbs = set(STEMS)

    def point(words):
        x, y, z = map(int, words)
        return 830 - z, y - 154, 960 - x

    for line in commands:
        args = line.split()
        keep = args[-1] == "keep"
        material, _, state = args[-2 if keep else -1].partition("[")
        p = point(args[1:4])
        q = point(args[4:7]) if args[0] == "fill" else p
        for t in product(*(range(min(a, b), max(a, b)+1) for a, b in zip(p, q))):
            if keep and cells.get(t, "air") != "air":
                continue
            cells[t] = material
            wood.pop(t, None)
            leaves.pop(t, None)
            if material in variants:
                assert state == "persistent=true]"
                leaves[t] = plus(t, NEIGHBOURS[variants[material]])
            elif material == "dark_oak_wood":
                wood[t] = None
            elif material in limbs:
                flags = dict(field.split("=") for field in state.rstrip("]").split(","))
                assert set(flags) == set(NEIGHBOURS)
                number = sum(2**i for i,k in enumerate(NEIGHBOURS) if flags[k] == "false")
                assert 0 < number < BOLE + len(TAPER)
                assert material == STEMS[sum(t)&1]
                if number >= BOLE:
                    wood[t] = {plus(t, (0,-1,0))}
                else:
                    wood[t] = {plus(t, DIRECTIONS[(number - 1) % len(DIRECTIONS)])}

    solids = {"mossy_cobblestone", "mossy_stone_bricks", "moss_block",
              "andesite", "gravel", "tuff", "stone"}
    for (x, y, z), m in cells.items():
        if m in solids and y > -3:
            under = cells.get((x, y-1, z))
            assert under in solids | {"dark_oak_wood", "spruce_wood"}, (x, y, z, m, under)
        if m == "pink_petals":
            assert cells.get((x, y-1, z)) == "moss_block", (x, y, z)
        if m == "lantern":
            assert (cells.get((x, y-1, z)) in {"dark_oak_log", "chiseled_stone_bricks",
                                             "mossy_stone_bricks"}
                    or cells.get((x, y+1, z)) == "red_concrete"), (x, y, z)
    for q, p in leaves.items():
        assert p in wood, ("missing twig", p, q)
    graph = {p: set() for p in wood}
    for p, links in wood.items():
        if links is None:
            links = {plus(p, d) for d in NEIGHBOURS.values() if wood.get(plus(p, d), False) is None}
        for q in links:
            assert q in wood, ("open branch", p, q)
            graph[p].add(q)
            graph[q].add(p)
    rooted = {p for p in wood if p[1] == -2}
    todo = list(rooted)
    while todo:
        for q in graph[todo.pop()] - rooted:
            rooted.add(q)
            todo.append(q)
    assert len(leaves) > 800 and len(rooted) == len(wood), sorted(set(wood) - rooted)[:5]
    return wood, leaves


def socket_test(z):
    import math
    from branches import CENTER, elbow

    def model(name):
        return json.loads(z.read(f"assets/ginkgo/models/block/{name}.json"))["elements"]

    # Rotate a baked point around the model's single pivot. The distance
    # to the imaginary extension of each rod must also lie within the rod.
    def touches(rod, anchor):
        v = np.array(anchor, dtype=float)
        if "rotation" in rod:
            rot = rod["rotation"]
            a = "xyz".index(rot["axis"])
            i, j = (a + 1) % 3, (a + 2) % 3
            t = -math.radians(rot["angle"])
            v -= rot["origin"]
            v[i], v[j] = (v[i]*math.cos(t)-v[j]*math.sin(t), v[i]*math.sin(t)+v[j]*math.cos(t))
            v += rot["origin"]
        return bool(np.all(v >= rod["from"]) and np.all(v <= rod["to"]))

    def connected(rods, pins, joints):
        # Connect pins inside the same rod. Every declared branch endpoint
        # must be joined, even when a single diagonal bypasses the centre.
        seen = {pins[0]}
        for _ in range(len(rods)):
            for rod in rods:
                if any(touches(rod, p) for p in seen):
                    seen.update(p for p in pins + joints if touches(rod, p))
        assert set(pins) <= seen, (pins, seen)
        for rod in rods:
            assert np.all(np.array(rod["from"]) >= -16)
            assert np.all(np.array(rod["to"]) <= 32)

    for block in STEMS:
        table = json.loads(z.read(f"assets/minecraft/blockstates/{block}.json"))["variants"]
        for level in range(len(TAPER)):
            entry = table[address(BOLE + level)]
            assert entry["model"] == f"ginkgo:block/trunk/{level}"
            rods = model(f"trunk/{level}")
            connected(rods, [(8, 0, 8), CENTER, (8, 16, 8)], [])
        for tier in range(1,len(WIDTHS)+1):
            for direction in DIRECTIONS:
                key = shape(direction,tier)
                bend = STEMS.index(block)
                rods = model(f"limb/{key}_{bend}")
                assert table[address(key)]["model"] == f"ginkgo:block/limb/{key}_{bend}"
                a, b = parent(direction), CENTER
                connected(rods, [a,b], [elbow(a, bool(bend))])
    for k, (inlet, species) in enumerate(STOCK.items()):
        variants = json.loads(z.read(f"assets/minecraft/blockstates/{species}_leaves.json"))["variants"]
        assert variants["persistent=false"] == {"model": f"minecraft:block/{species}_leaves"}
        for entry in variants["persistent=true"]:
            name = entry["model"].split("/")[-1]
            anchor = list(parent(NEIGHBOURS[name.split("_")[0]]))
            for _ in range(entry["y"] // 90):
                anchor[0], anchor[2] = 16-anchor[2], anchor[0]
            assert tuple(anchor) == parent(NEIGHBOURS[inlet])
            elements = model(name)
            rods = [r for r in elements if len(r["faces"]) >= 4]
            pins = [parent(NEIGHBOURS[name.split("_")[0]])]
            for plate in elements:
                if len(plate["faces"]) >= 4:
                    continue
                faces = plate["faces"]
                axis = next(f for f in ("south", "up", "east") if f in faces)
                a, b = faces.values()
                assert a["texture"] == b["texture"]
                u, v, x, y = a["uv"]
                assert b["uv"] == ([u,y,x,v] if axis == "up" else [x,v,u,y])
                # The bottom centre texel is the twig, including reversed UVs.
                root = [(p+q)/2 for p, q in zip(plate["from"], plate["to"])]
                i = 2 if axis == "up" else 1
                flip = (v == 16) == (axis == "up")
                root[i] = plate["from" if flip else "to"][i]
                assert math.dist(root, plate["rotation"]["origin"]) < 1.e-12, (name, plate)
                pins.append(tuple(root))
            connected(rods, pins, [CENTER])


def standalone_test(folder):
    path = folder / "twig.zip"
    canopy.build(path, 128)
    states = "assets/minecraft/blockstates/"
    with ZipFile(path) as z:
        assert z.testzip() is None
        assert [k for k in z.namelist() if k.startswith(states)] == [states + "oak_leaves.json"]
        variants = json.loads(z.read(states + "oak_leaves.json"))["variants"]
        assert variants["persistent=false"] == {"model": "minecraft:block/oak_leaves"}
        assert {(v["model"], v["y"]) for v in variants["persistent=true"]} == {
            ("ginkgo:block/down_" + tone, y)
            for tone in ("amber", "gold") for y in range(0, 360, 90)
        }
        assert all("lily_pad" not in k and "limb/" not in k for k in z.namelist())


def fallen_test(z):
    parts = json.loads(z.read("assets/minecraft/blockstates/pink_petals.json"))["multipart"]
    for i, facing in enumerate(("north", "east", "south", "west")):
        for n in range(1, 5):
            models = [(p["apply"]["model"], p["apply"]["y"]) for p in parts
                      if p["when"]["facing"] == facing and str(n) in p["when"]["flower_amount"].split("|")]
            expected = (["ginkgo:block/fallen"] if n == 4 else
                        [f"minecraft:block/pink_petals_{j}" for j in range(1, n+1)])
            assert models == [(name, 90*i) for name in expected]


def texture_test(folder, size):
    path = folder / f"ginkgo-{size}.zip"
    canopy.build(path, size, pond=True)
    with ZipFile(path) as z:
        assert z.testzip() is None
        files = z.namelist()
        assert len(files) == len(set(files))
        assert json.loads(z.read("pack.mcmeta"))["pack"]["pack_format"] == 34
        socket_test(z)
        fallen_test(z)
        pads = json.loads(z.read("assets/minecraft/models/block/lily_pad.json"))
        assert pads["textures"]["a"] == "ginkgo:block/gold"
        assert len(pads["elements"]) == 2
        assert sum(key.endswith(".png") for key in files) == 9
        coverages = []
        for name in ["gold", "amber"]:
            keys = (f"assets/ginkgo/textures/block/{name}{s}.png" for s in ["", "_s", "_n"])
            base, lab, normals = [np.asarray(Image.open(io.BytesIO(z.read(k)))) for k in keys]
            assert base.shape == lab.shape == normals.shape == (size, size, 4)
            visible = base[:, :, 3] > 0
            assert 0.1 < visible.mean() < 0.75
            assert np.all(base[visible, 3] == 255)
            assert np.ptp(lab[visible, 0]) > 30
            slope = (normals[visible, :2].astype(float) - 128) / 127
            assert .15 < np.linalg.norm(slope, axis=1).max() < 1
            mask = Image.fromarray(base[:, :, 3]).copy()
            ImageDraw.floodfill(mask, (size // 2, size-1), 0)
            assert mask.getbbox() is None, ("detached leaf", size, name)
            coverages.append(visible.mean())
        return coverages


def world_test(folder):
    commands = garden.layout()
    assert commands == garden.layout(37) and commands != garden.layout(130)
    assert garden.bounds(commands) == [(893, 977), (151, 179), (786, 874)]
    for cmd in commands:
        words = cmd.split()
        assert words[0] in {"fill", "setblock"}
        if words[0] == "fill":
            assert prod(abs(int(a) - int(b)) + 1 for a, b in zip(words[1:4], words[4:7])) <= 32768
    print("Rooted wood cells and attached leaf sprays:", verify_flow(commands))
    for seed in (0, 3, 17, 77, 130, 1000):
        verify_flow(garden.layout(seed))
    pack = folder / "garden.zip"
    garden.data_pack(pack, commands)
    with ZipFile(pack) as z:
        assert z.testzip() is None
        assert json.loads(z.read("pack.mcmeta"))["pack"]["pack_format"] == 48
        assert all("/tags/" not in k for k in z.namelist())
        path = "data/ginkgo/function/"
        assert all(path + name + ".mcfunction" in z.namelist() for name in garden.CAMERAS)
        assert z.read(path + "place/garden.mcfunction").decode().splitlines()[:-1] == commands
    for installed in (False, True):
        out = folder / f"shots-{installed}.txt"
        garden.shots(out, commands, installed)
        lines = out.read_text(encoding="utf-8").splitlines()
        assert [line.split("|")[0] for line in lines] == list(garden.CAMERAS)
        assert ("function ginkgo:build" in lines[1]) == installed


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as temp:
        folder = Path(temp)
        world_test(folder)
        standalone_test(folder)
        covers = [texture_test(folder, side) for side in (128, 256, 512, 1024)]
        assert np.ptp(covers, axis=0).max() < .01
        print("PASS canopy geometry, UVs, colour, LabPBR, deterministic layout, cameras and pack structure")
        print("Covered area, gold/amber from 128 to 1024", np.round(covers, 4))
