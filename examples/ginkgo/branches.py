"""Block models shared by the garden generator and the resource pack.

The garden uses its own local frame. +x points north, +z points west.
Model coordinates follow the game (x east, z south) in sixteenths.
"""

from itertools import product
import math

# Direction from a twig to its parent, not the direction of growth.
NEIGHBOURS = {
    "north": (1, 0, 0), "east": (0, 0, -1), "south": (-1, 0, 0),
    "west": (0, 0, 1), "up": (0, 1, 0), "down": (0, -1, 0),
}
# Only player-placed (persistent) leaves switch to the garden models.
# Tree updates can rewrite distance, so it cannot encode orientation.
STOCK = dict(zip(NEIGHBOURS, ("birch", "acacia", "jungle", "dark_oak", "mangrove", "oak")))
# Grid distance and water level change when blocks update. Encode the
# previous joint in a fixed block model instead, never in distance.
# Alternate the stock by cell parity to keep each six-bit pattern stable
# when a neighbouring mushroom block of the same family would connect.
STEMS = ("mushroom_stem", "brown_mushroom_block")
DIRECTIONS = [d for d in product((-1, 0, 1), repeat=3) if 1 <= sum(map(abs, d)) <= 2]
WIDTHS = (1.14, 2.65, 5.85)
CENTER = (8, 8, 8)
BOLE = 1 + len(WIDTHS) * len(DIRECTIONS)
TAPER = (16.6, 15.05, 13.55, 12.1, 10.45, 8.90, 7.3)


def shape(d, tier):
    return 1 + DIRECTIONS.index(d) + (tier-1) * len(DIRECTIONS)


def address(code):
    return ",".join(n + ("=false" if code >> k & 1 else "=true") for k, n in enumerate(NEIGHBOURS))


def parent(d):
    x, y, z = d
    return (8-16*z, 8+16*y, 8-16*x)


TWIG = {"particle": "#a", "a": "ginkgo:block/gold", "b": "ginkgo:block/amber", "bark": "ginkgo:block/rind"}
BARK = {"particle": "#bark", "bark": "ginkgo:block/rind"}


def plus(p, d):
    return tuple(a + b for a, b in zip(p, d))


def side(name):
    x, y, z = NEIGHBOURS[name]
    return (8 - 8 * z, 8 + 8 * y, 8 - 8 * x)


def stick(p, q, width, pad=0):
    """A rod, optionally mitred across a 90-degree turn."""
    axes = [k for k in range(3) if p[k] != q[k]]
    assert len(axes) in (1, 2)
    start = list(p)
    obj = {}
    if len(axes) == 2:
        axis = 3 - sum(axes)
        a, b = sorted(axes, key=lambda k: abs(p[k] - q[k]), reverse=True)
        if p[a] > q[a]:
            start, q = list(q), p
        dy, dx = q[b] - start[b], q[a] - start[a]
        # An element can rotate around only one axis in the pack format.
        angle = math.degrees(math.atan2(dy, dx))
        angle = angle if a == (axis + 1) % 3 else -angle
        snapped = 22.5 * round(angle / 22.5)
        assert abs(angle - snapped) < .00001 and abs(snapped) in (22.5, 45)
        obj["rotation"] = {"origin": list(start), "axis": "xyz"[axis], "angle": snapped}
        length = math.dist(start, q)
    else:
        a = axes[0]
        if p[a] > q[a]:
            start, q = list(q), p
        length = q[a] - start[a]
    first = [v - width / 2 for v in start]
    last = [v + width / 2 for v in start]
    first[a], last[a] = start[a] - pad, start[a] + length + pad
    obj["from"], obj["to"] = first, last
    # Run the grain lengthwise, including the horizontal limbs.
    obj["faces"] = {}
    for name in NEIGHBOURS:
        direction = side(name)
        end = direction[a] != 8
        turn = a == 0 or (a == 2 and direction[0] != 8)
        w = min(16, width * (1.15 if width > 4 else 2.5))
        h = w if end else min(16, length * 1.5)
        obj["faces"][name] = {"texture": "#bark", "uv": [0, 0, w, h], "rotation": 90 if turn else 0}
    return obj


def elbow(p, flip):
    """Return a joint reachable from either endpoint in one model element."""
    axes = [k for k in range(3) if p[k] != 8]
    middle = [(8 + x) / 2 for x in p]
    if len(axes) == 1:
        # tan(pi/8). Both halves meet and all the tips stay on the grid.
        bend = (axes[0] + (1 if flip else 2)) % 3
        middle[bend] += (8 if flip else -8) * (math.sqrt(2) - 1)
    else:
        # For a diagonal, use complementary 22.5 and 67.5 degree slopes.
        for i, k in enumerate(axes):
            s = 1 / math.sqrt(2) if (i == 0) == flip else 1 - 1 / math.sqrt(2)
            middle[k] = 8 + (p[k] - 8) * s
    return tuple(middle)


def limb(delta, step, flip):
    p = parent(delta)
    thickness = WIDTHS[step-1]
    mid = elbow(p, flip)
    return [stick(p, mid, thickness, .19*thickness),
            stick(mid, CENTER, .73*thickness, .23*thickness)]


def bole(level):
    """Four crossing bars fill an octagon. Each pair of facets ends at a different height."""
    diameter = TAPER[level]
    short = diameter * (math.sqrt(2) - 1)

    def joint(k, bar):
        # Stagger the joints while keeping adjacent facets in contact.
        # The end profile can repeat at the top of very tall trees.
        offsets = (-2.35, 1.13, 2.52, -1.24)
        return 0 if not k else offsets[(bar+k) % 4]

    ribs = []
    for bar in range(4):
        last = level == len(TAPER)-1
        start = joint(level, bar) - (0 if last else .125)
        end = 16 + joint(level if last else level+1, bar)
        rod = stick((8, start, 8), (8, end, 8), short)
        axis = (bar % 2) * 2
        rod["from"][axis] = 8 - diameter/2
        rod["to"][axis] = 8 + diameter/2
        if bar >= 2:
            rod["rotation"] = {"origin": list(CENTER), "axis": "y", "angle": 45}
        for face, info in rod["faces"].items():
            if face in ("up", "down"):
                continue
            # Align the grain along each facet's centreline. A narrower
            # section exposes less of the texture at the same texel scale.
            centre = (3.95, 6.62, 9.37, 12.05)[bar]
            span = min(3.76, .5*short if side(face)[axis] != 8 else .32*diameter)
            info["uv"] = [centre-span, 0, centre+span, 16]
        ribs.append(rod)
    if level == 0:
        for dx, dz, height in ((1,0,15), (-1,0,12), (0,1,16), (0,-1,11)):
            offset = (height+1.5) * (math.sqrt(2)-1)
            base = 4.2 + offset
            ribs.append(stick((8+dx*4.2, height, 8+dz*4.2),
                              (8+dx*base, -1.5, 8+dz*base), 6.4))
    return ribs


def card(tex, root, span, width, orientation, axis, angle):
    """Pin the middle of the texture's bottom edge at a woody joint."""
    x, y, z = root
    half = width * .5
    reverse = span < 0
    if orientation == "level":
        # +Z on an up face follows increasing V.
        a, b = sorted((z, z + span))
        start, end = [x - half, y, a], [x + half, y, b]
        front, back = "up", "down"
        reverse = not reverse
    else:
        a, b = sorted((y, y + span))
        if orientation == "edge":
            start, end = [x, a, z - half], [x, b, z + half]
            front, back = "east", "west"
        else:
            start, end = [x - half, a, z], [x + half, b, z]
            front, back = "south", "north"
    u, v = (16, 0) if reverse else (0, 16)
    return {
        "from": start, "to": end,
        "rotation": {"origin": list(root), "axis": axis, "angle": angle},
        "faces": {
            front: {"texture": tex, "uv": [0, u, 16, v]},
            back: {"texture": tex, "uv": [0, v, 16, u] if front == "up" else [16, u, 0, v]},
        },
    }


def rosette(inlet, late):
    """Two pairs of small sprays along a bowed shoot, a tuft at the tip."""
    p = parent(NEIGHBOURS[inlet])
    joint = elbow(p, late)
    side = 1 if late else -1
    left = (4, 8 + side * 4, 8)
    right = (12, 8 - side * 4, 8)
    a, b = ("#b", "#a") if late else ("#a", "#b")
    root = stick(p, joint, .82, .2)
    shoot = stick(joint, CENTER, .66, .25)
    # A hinge parallel to a card edge preserves its two winding orders
    # after the game's per-vertex rounding, including at the far edge
    # of the section. Keep open space between the individual sprigs.
    return [
        root, shoot,
        stick(CENTER, left, .54, .23), stick(CENTER, right, .48, .24),
        card(b, joint, 9.5, 11, "face", "x", -45),
        card(a, joint, -9.5, 10.5, "edge", "z", -45),
        card(a, joint, 10.5, 12, "level", "x", 22.5),
        card(a, left, 10, 11, "level", "x", -22.5),
        card(b, left, -9, 10, "edge", "z", -45),
        card(a, left, -10, 10, "level", "x", -22.5 * side),
        card(a, right, 9.5, 11, "level", "x", 22.5),
        card(a, right, -9, 11, "edge", "z", 45),
        card(b, right, 10, 10, "face", "x", -45),
        card(a, CENTER, 11, 10, "edge", "z", -45 * side),
        card(a, CENTER, -10, 10.5, "level", "x", 22.5),
    ]


def model(elements, textures=BARK):
    return {"ambientocclusion": False, "textures": textures, "elements": elements}


def write_models(add, garden):
    root = "assets/ginkgo/models/block/"
    for late in (False, True):
        for inlet in (("north", "up", "down") if garden else ("down",)):
            name = inlet + ("_amber" if late else "_gold")
            add(root + name + ".json", model(rosette(inlet, late), TWIG))
    states = "assets/minecraft/blockstates/"
    # Natural trees have no branch sockets. Without the garden only
    # expose the downward joint, designed for the top of a log.
    for i, (inlet, stock) in enumerate(STOCK.items()):
        if not garden and inlet != "down":
            continue
        name = stock + "_leaves"
        vertical = inlet in ("up", "down")
        base = inlet if vertical else "north"
        add(states + name + ".json", {"variants": {
            "persistent=false": {"model": "minecraft:block/" + name},
            "persistent=true": [
                {"model": "ginkgo:block/" + base + "_" + tone, "y": y}
                for y in (range(0, 360, 90) if vertical else [i * 90]) for tone in ("gold", "amber")
            ],
        }})
    if not garden:
        return
    # Two bends per heading. The end of either one is the same joint.
    for age in range(1, len(WIDTHS)+1):
        for direction in DIRECTIONS:
            key = shape(direction, age)
            for bend in (0, 1):
                geometry = limb(direction, age, bool(bend))
                add(root + f"limb/{key}_{bend}.json", model(geometry))
    for level in range(len(TAPER)):
        add(root + f"trunk/{level}.json", model(bole(level)))
    for stock in STEMS:
        entries = {}
        for code in range(64):
            path = "minecraft:block/" + stock
            if 0 < code <= len(DIRECTIONS)*len(WIDTHS):
                path = f"ginkgo:block/limb/{code}_{STEMS.index(stock)}"
            elif BOLE <= code < BOLE + len(TAPER):
                path = f"ginkgo:block/trunk/{code - BOLE}"
            entries[address(code)] = {"model": path}
        add(states + stock + ".json", {"variants": entries})
    # Full bark on every side, even against a thin branch in the next cell.
    log = stick((8, 0, 8), (8, 16, 8), 16)
    add(root + "trunk.json", model([log]))
    add(states + "dark_oak_wood.json", {"variants": {
        "axis=y": {"model": "ginkgo:block/trunk"},
        "axis=x": {"model": "minecraft:block/dark_oak_wood", "x": 90, "y": 90},
        "axis=z": {"model": "minecraft:block/dark_oak_wood", "x": 90},
    }})
