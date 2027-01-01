"""Create a self-contained Java Edition 1.21.1 test garden for an empty world.

This script only writes an archive or a list of shots. The game builds the
garden on request. The reference location faces west across the sunset.
"""

import argparse
import json
import math
import random
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

from grove import Grove


def loc(x, y, z):
    """Use local garden coordinates. +z follows the path through the gate."""
    return f"{960 - z} {154 + y} {830 - x}"


def tp(x, y, z, yaw, pitch):
    return f"tp @s {loc(x - 0.5, y, z - 0.5)} {yaw} {pitch}"


CAMERAS = {
    # name, time of day, pose, seconds to settle for the QA runner
    "arrival": (10100, tp(0, 4, 16, 90, 12), 5),
    "pool": (12020, tp(2.06, 1.18, 0.58, 81, -4.5), 9),
    "lantern": (12795, tp(-0.26, 0.73, 3.4, 93, -5), 5),
    "canopy": (10550, tp(0.46, 2.16, 0.42, 68, -3.8), 5),
    "ripple": (10200, tp(-1, 0.12, 4.4, 92, -11), 5),
    "gilt": (11960, tp(0.4, 1.98, 0.3, 71, -6), 5),
    "drift": (10300, tp(0.19, 0.06, 1, 88, 23), 5),
    "moon": (22778, tp(1.75, 0.55, 2.4, 86.5, -2), 5),
    "bough": (22790, tp(0.32, 1.78, 0.42, 70, -5), 5),
    "grove": (9150, tp(7, 5.65, -8, 42, .5), 6),
    "crown": (8100, tp(6, 5.9, -13, 50, -4.5), 6),
    "roots": (9050, tp(2.7, 3.4, -7.1, 41.5, -9.5), 6),
    "shade": (7250, tp(-.6, 1.74, 7.35, -48, -24), 5),
    "fork": (10200, tp(-.35, 1.28, -2.8, 46, -21), 5),
}


def layout(seed=37):
    """Return reproducible block commands. Do not read or write a game save."""
    rng = random.Random(seed)
    commands = []
    evergreen = []
    herbs = []
    ground = {}
    moss = set()
    rock_types = {"stone", "andesite", "mossy_cobblestone", "tuff", "mossy_stone_bricks",
                  "moss_block", "gravel"}

    def mark(x, y, z, mat):
        if ground.get((x, z), -4) <= y:
            ground[x, z] = y
            if mat == "moss_block":
                moss.add((x,z))
            else:
                moss.discard((x,z))

    def block(x, y, z, m):
        if m in {"flowering_azalea", "fern", "short_grass", "red_tulip", "azalea",
                 "moss_carpet", "orange_tulip"}:
            herbs.append((x, y, z, m))
            return
        if m in rock_types:
            mark(x, y, z, m)
        commands.append(f"setblock {loc(x, y, z)} {m}")

    def box(x, y, z, a, b, c, m):
        line = f"fill {loc(x, y, z)} {loc(a, b, c)} {m}"
        if m.endswith("_leaves[persistent=true]"):
            # Place evergreen foliage last. Never cut into a hillside
            # or replace a stem, lantern, stone or a ginkgo leaf.
            evergreen.append(line + " keep")
            return
        if m in rock_types:
            for u in range(min(x, a), max(x, a)+1):
                for v in range(min(z, c), max(z, c)+1):
                    mark(u, max(y, b), v, m)
        commands.append(line)

    def stand(x, z):
        box(x, -2, z, x, 1, z, "andesite")
        block(x, 2, z, "chiseled_stone_bricks")
        block(x, 3, z, "lantern")

    def rock(x, z, w, d, h):
        box(x-w, -2, z-d, x+w, -1, z+d, "stone")
        for y in range(h + 1):
            mat = rng.choice(("stone", "andesite", "mossy_cobblestone", "tuff", "mossy_stone_bricks"))
            box(x - w, y, z - d, x + w, y, z + d, mat)
            w = max(0, w - 1)
            d = max(0, d - 1)
        if h > 1 and rng.random() < 0.6:
            block(x, h + 1, z, "moss_carpet")

    grove = Grove(seed)
    tree = grove.tree

    spines = []

    def conifer(x, y, z, h):
        spines.append((x, y + h - 2, z))
        for i in range(h - 2):
            r = min(4, (h - i + 1) // 3) - i % 2
            if r < 1:
                continue
            box(
                x - r,
                y + i + 2,
                z - r + 1,
                x + r,
                y + i + 2,
                z + r - 1,
                "spruce_leaves[persistent=true]",
            )
            box(
                x - r + 1,
                y + i + 2,
                z - r,
                x + r - 1,
                y + i + 2,
                z + r,
                "spruce_leaves[persistent=true]",
            )
        for dx,dz in ((1,0),(0,-1),(-1,0),(0,1)):
            box(x+dx, y+h-3, z+dz, x+dx, y+h-1, z+dz, "spruce_leaves[persistent=true]")
        box(x, y+h-1, z, x, y+h+1, z, "spruce_leaves[persistent=true]")

    def hillside(sign):
        # Keep the approach from the water open. A low mossy apron
        # meets the gravel, rising to a second ridge beyond the trees.
        land = random.Random(317 * seed + sign)
        trees = set()
        for a in range(8, 43, 2):
            for z in range(-15, 33, 2):
                x = a * sign
                if z >= a * 1.26 - 3:
                    continue
                rise = .28 * (a - 7) + .024 * abs(z)
                ridge = (1.35 * math.sin(.31*z + sign) + 1.6 * math.cos(.38*a + z*.15)
                         + .7 * math.cos(.64*z - sign * .4*a))
                h = max(1, round(1.4 + rise + min(1, rise*.65) * ridge))
                if z <= -9:
                    h = max(1, h - 2)
                box(x, -2, z, x + sign, h-1, z+1, "tuff" if h > 4 else "gravel")
                box(x, h, z, x + sign, h, z+1, "moss_block")
                if 15 < a < 38 and -12 < z < 29 and land.random() < .165:
                    if not any((a-u)**2 + (z-v)**2 < 21 for u, v in trees):
                        trees.add((a, z))
                        height = land.randint(6, min(17, 24-h))
                        conifer(x, h, z, height)
                        continue
                if a >= 10 and land.random() < .28:
                    box(x, h+1, z, x + sign, h+1, z+1, "azalea_leaves[persistent=true]")
                elif land.random() < .20:
                    block(x, h+1, z, "mossy_cobblestone")
                else:
                    for i in range(land.randrange(4)):
                        m = land.choice(("fern", "short_grass", "moss_carpet", "azalea", "orange_tulip"))
                        block(x + sign * land.randrange(2), h+1, z + land.randrange(2), m)

        for a, z, h in [(16, -3, 10), (17, 5, 12), (21, -8, 16), (16, 10, 17), (22, 11, 14)]:
            conifer(a*sign, 2, z, h)

    def gate(x, d):
        red = "red_concrete"
        cap = "polished_blackstone_bricks"
        grey = "polished_blackstone_brick_slab"
        beam = "crimson_hyphae"
        for s in (-1, 1):
            a = x + 4 * s
            box(a - 1, -1, d - 1, a + 1, 0, d + 1, "polished_deepslate")
            box(a, 1, d, a, 2, d, cap)
            box(a, 3, d, a, 9, d, red)
            box(a - 1, 8, d, a + 1, 8, d, beam)
            block(a + 2 * s, 7, d, "polished_blackstone")
        box(x - 5, 7, d, x + 5, 7, d, red)
        box(x, 7, d, x, 9, d, beam)
        block(x, 8, d - 1, "gilded_blackstone")
        for s in (-1, 1):
            block(x + 3 * s, 6, d, "lantern[hanging=true]")
            block(x + 4 * s, 7, d - 1, "chiseled_polished_blackstone")
        box(x - 6, 9, d - 1, x + 6, 9, d + 1, red)
        box(x - 6, 10, d - 1, x + 6, 10, d + 1, grey)
        for s in (-1, 1):
            a = x + 7 * s
            box(a, 9, d - 1, a, 9, d + 1, "crimson_slab[type=top]")
            box(a, 10, d - 1, a, 10, d + 1, cap)
            box(a + s, 10, d - 1, a + s, 10, d + 1, grey + "[type=top]")
            block(a + s, 11, d, grey)
            block(a + s, 11, d - 1, "polished_blackstone_brick_stairs[facing=west]")
            block(a + s, 11, d + 1, "polished_blackstone_brick_stairs[facing=east]")

    def build():
        # A still lake and an open horizon to the west.
        for y in (-3, -2, -1, 0):
            box(-43, y, -16, 43, y, 66, "stone" if y == -3 else "water")
        for s in (-1, 1):
            box(44 * s, -3, -17, 44 * s, 0, 67, "stone")
        for z in (-17, 67):
            box(-44, -3, z, 44, 0, z, "stone")
        for s in (-1, 1):
            # Broken banks with a shallow step of submerged gravel.
            for z in range(-6, 56, 2):
                edge = round(4 + z * 0.42 + math.sin(z * 0.41 + s) * 1.6)
                x = s * max(4, edge)
                box(x - 2 * s, -2, z, 42 * s, -1, z + 1, "gravel")
                box(x, 0, z, 42 * s, 1, z + 1, "stone")
                box(x, 1, z, 42 * s, 1, z + 1, "moss_block")
                h = 1 + int(1.6 + 0.93 * math.cos(0.26 * z + s))
                box(x + 2 * s, 1, z, 42 * s, h, z + 1, "moss_block")
                if z > 3:
                    rock(x - s, z, 1, 1, rng.randint(0, 1))
                    if rng.random() < 0.84:
                        rock(x + s, z, 1, 1, rng.randint(1, 3))
                    for j in range(rng.randint(1, 4)):
                        a = x + s * rng.randint(2, 6)
                        block(
                            a,
                            h + 1,
                            z + rng.randrange(2),
                            rng.choice(("flowering_azalea", "fern", "red_tulip", "short_grass")),
                        )
                    if rng.random() < 0.65:
                        box(
                            x + s,
                            1,
                            z,
                            x + 2 * s,
                            h + 1,
                            z + 1,
                            "flowering_azalea_leaves[persistent=true]",
                        )
        for s in (-1, 1):
            for z in range(29, 61, 3):
                x = s * max(8, round((55 - z) * 0.75) + rng.randint(0, 5))
                h = rng.randint(1, 2)
                box(x, -2, z, 43 * s, h, z + 2, "moss_block")
                rock(x - s, z, 1, 1, h)
                box(x, h + 1, z, x + 3 * s, h + 2, z + 1, "azalea_leaves[persistent=true]")
                conifer(x + 5 * s, h, z, rng.randint(8, 16))
                conifer(x + 12 * s, h, z, rng.randint(12, 22))
                if z % 2:
                    tree(x + 4 * s, h + rng.randint(4, 9), z, s)
        hillside(-1)
        hillside(1)
        for dx, dz, w, h in [(-6,-3,1,1),(-9,0,1,3),(-6,6,1,2),(-10,4,2,3),(9,3,2,3)]:
            rock(dx, dz, w, 1, h)
        for x,z in [(-5,-1),(-6,-2),(-8,3),(-9,4),(-11,-1),(-10,1),(-7,5),(8,2)]:
            box(x, 0, z, x+1, 2, z+1, "azalea_leaves[persistent=true]")
        # The near leader stands beside a terrace. Slope the moss back
        # so the root flare is visible all the way down to the path.
        for x, z, height in ((-6, 0, 1), (-6, -1, 1), (-7, 0, 2), (-7, 1, 2)):
            top = ground[x, z]
            if top > height:
                box(x, height+1, z, x, top, z, "air")
                ground[x, z] = height
                block(x, height, z, "moss_block")
        tree(-9, 10, 9, 1, True)
        tree(-6, 8, 1, 1, True)
        tree(11, 10, 14, -1, True)
        tree(-14, 8, 20)
        tree(16, 7, 25)
        for x, z, h in [
            (-18, 27, 16),
            (-16, 19, 13),
            (-8, 12, 11),
            (13, 21, 8),
            (13, 17, 11),
            (17, 16, 18),
            (22, 22, 17),
        ]:
            conifer(x, 2, z, h)
        grove.near()
        gate(0, 23)
        for i in range(0, 22):
            a = round(1.45 + 5 * math.sin((i + 2) * 0.176) - 0.02 * i)
            z = i + 1
            for b in range(a-1, a+2):
                if ground.get((b, z), 0) > 1:
                    box(b, 2, z, b, ground[b, z], z, "air")
                    ground[b, z] = 1
                moss.discard((b, z))
            box(a - 1, 1, z, a + 1, 1, z, "stone_brick_slab" if i % 3 else "andesite_slab")
            if i % 4 == 0:
                block(a, 1, z, "mossy_stone_brick_slab")
        stand(-5, 12)
        stand(8, 16)
        for x, z in [(-6, 11), (9, 15), (10, 13), (-4, 5), (-5, 5), (6, 4), (8, 18)]:
            rock(x, z, 1, 1, rng.randint(1, 2))
        box(-4, 1, 3, -2, 3, 4, "air")
        box(-4, -2, 4, -3, 0, 4, "andesite")
        block(-4, 1, 4, "mossy_stone_brick_slab")
        block(-3, 1, 4, "mossy_stone_bricks")
        block(-3, 2, 4, "lantern")
        for x, z in [
            (-3, 9),
            (-3, 8),
            (-4, 7),
            (-3, 11),
            (-2, 6),
            (-2, 11),
            (3, 9),
            (2, 8),
            (2, 9),
            (3, 11),
        ]:
            block(x, 1, z, "lily_pad")
        for x, z in [
            (-1, 3),
            (0, 3),
            (-1, 4),
            (-2, 4),
            (0, 5),
            (2, 4),
            (3, 5),
            (-1, 9),
            (4, 10),
            (-4, 14),
            (0, 12),
            (3, 16),
            (2, 13),
            (-1, 20),
        ]:
            block(x, 1, z, "lily_pad")
        for x, z in [(-3, 16), (3, 14), (-5, 20), (8, 10), (4, 18), (1, 16)]:
            if ground.get((x, z), 0) > 0:
                box(x, 1, z, x, ground[x, z], z, "air")
                ground[x, z] = 0
            block(x, 0, z, "dark_oak_log")
            block(x, 1, z, "lantern")
        # Distant landforms are offset to leave a strip of open water.
        for k in range(28):
            x = 26 - k
            h = 2 + round(6 * math.exp(-(((k - 7) / 6) ** 2)) + 1.4 * math.sin(k * 0.4))
            box(x, -2, 59, x, h, 65, "stone")
            box(x, h, 59, x, h, 65, "moss_block")
            if k % 4 == 1 and x > 3:
                conifer(x, h, 63, rng.randint(4, 8))
            elif x in (0, 1, 3):
                block(x, h+1, 61, "azalea_leaves[persistent=true]")
        for x, z in [(-3, 6), (-5, 7), (-7, 11), (7, 13), (10, 10), (6, 5), (7, 4)]:
            box(x, 1, z, x, 2, z, "flowering_azalea_leaves[persistent=true]")

    build()
    # A later leaf fill must not replace the stem of an earlier conifer.
    for x, h, z in spines:
        box(x, -2, z, x, h, z, "spruce_wood")
    grove.flush(block, ground)
    scatter = random.Random(seed+99)
    for (x, z), h in sorted(ground.items()):
        d2 = min((x-a)**2 + (z-b)**2 for a,b in [(-9,9), (-6,1), (11,14)])
        if 0 < d2 < 56 and scatter.random() < .9 - d2/80:
            facing = scatter.choice(("north", "south", "west", "east"))
            item = f"pink_petals[facing={facing},flower_amount=4]"
            # The block can only survive on soft ground. Exclude pond,
            # path and garden fixtures, even at another seed.
            if h > 0 and (x,z) in moss:
                commands.append(f"setblock {loc(x, h+1, z)} {item} keep")
    commands.extend(evergreen)
    for x, y, z, plant in herbs:
        if ground.get((x, z)) == y-1:
            commands.append(f"setblock {loc(x, y, z)} {plant} keep")
    return commands


def bounds(commands):
    """Axis-aligned extent for the four chunk checks and the installation notes."""
    xyz = []
    for line in commands:
        words = line.split()
        for i in [1, 4] if words[0] == "fill" else [1]:
            xyz.append(tuple(map(int, words[i : i + 3])))
    return [(min(c), max(c)) for c in zip(*xyz)]


def data_pack(path, commands):
    (x0, x1), (y0, _), (z0, z1) = bounds(commands)
    corners = [(x, z) for x in (x0, x1) for z in (z0, z1)]
    loaded = " ".join(f"if loaded {x} {y0} {z}" for x, z in corners)
    with ZipFile(path, "x") as pack:

        def add(name, text):
            pack.writestr(ZipInfo(name), text + "\n", compress_type=ZIP_DEFLATED)

        def write(name, lines):
            add(f"data/ginkgo/function/{name}.mcfunction", "\n".join(lines))

        add(
            "pack.mcmeta",
            json.dumps({"pack": {"pack_format": 48, "description": "Evening Ginkgo / SpectralGI"}}),
        )
        # No load or tick hooks. Never install this pack in an existing build.
        # The first call should place the player at the centre of the test site.
        for name, (time, pose, _) in CAMERAS.items():
            write(
                name,
                [
                    "execute unless dimension minecraft:overworld run return fail",
                    "execute unless entity @s[type=minecraft:player] run return fail",
                    pose,
                    "time set " + str(time),
                ],
            )
        write(
            "build",
            [
                "execute unless dimension minecraft:overworld run return fail",
                "execute unless entity @s[type=minecraft:player] run return fail",
                *[
                    f'execute unless loaded {x} {y0} {z} run tellraw @s "Wait for all chunks at /function ginkgo:arrival before building."'
                    for x, z in corners
                ],
                f"execute {loaded} run function ginkgo:place/garden",
            ],
        )
        write("place/garden", [*commands, "function ginkgo:pool"])


def shots(path, commands, installed):
    settings = [
        "gamerule doFireTick false",
        "gamerule randomTickSpeed 0",
        "gamerule sendCommandFeedback false",
    ]
    with path.open("x", encoding="utf-8", newline="\n") as out:
        for name, (time, pose, settle) in CAMERAS.items():
            if name == "pool":
                setup = ["function ginkgo:build"] if installed else [*commands, pose]
                cmd = ";".join(settings + setup)
            else:
                cmd = f"function ginkgo:{name}" if installed else pose
            print(f"{name}|{time}|{cmd}|{settle}", file=out)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seed", type=int, default=37, help="Choose the rocks, flowers and branches")
    parser.add_argument("--out", type=Path, help="New data pack ZIP")
    parser.add_argument("--shots", type=Path, help="New QA shot list for a disposable world")
    parser.add_argument("--installed", action="store_true", help="Call the data pack from QA shots")
    args = parser.parse_args()
    if args.installed and args.shots is None:
        parser.error("--installed requires --shots")
    if not args.out and not args.shots:
        args.out = Path("Evening-Ginkgo-Garden.zip")
    commands = layout(args.seed)
    if args.out:
        data_pack(args.out, commands)
        print(args.out.resolve())
    if args.shots:
        shots(args.shots, commands, args.installed)
        print(args.shots.resolve())
    print(len(commands), "block commands. Overworld (x, y, z)", bounds(commands))


if __name__ == "__main__":
    main()
