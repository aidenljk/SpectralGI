"""Build a terraced rain courtyard in a copy of the coastal QA world."""
import argparse
from pathlib import Path


def shots():
    lines, commands = [], []

    def pos(x, y, z):
        return f"{1060+x} {65+y} {824+z}"

    def fill(start, end, material):
        commands.append(f"fill {pos(*start)} {pos(*end)} minecraft:{material}")

    def put(x, y, z, material):
        commands.append(f"setblock {pos(x, y, z)} minecraft:{material}")

    def shot(name, clock, pose, settle):
        commands.append(f"tp @s {pose}")
        lines.append(f"{name}|{clock}|{';'.join(commands)}|{settle}")
        commands.clear()

    commands.extend(["gamerule doTileDrops false", "gamerule randomTickSpeed 0"])
    shot("arrival", 6800, "1060 67 824 270 15", 5)
    fill((-6, -3, -13), (26, 16, 13), "air")
    commands.append("fillbiome 1052 52 808 1087 79 839 minecraft:plains")
    fill((-6, -3, -11), (25, -2, 11), "stone_bricks")
    fill((-6, -1, -11), (25, -1, 11), "polished_andesite")
    # The middle of the path collects water from two raised strips.
    # The same paving continues under a roof on the right.
    for z in (-4, 2):
        fill((-6, 0, z), (21, 0, z+2), "polished_andesite_slab")
    for x in (-4, 2, 7, 12, 17):
        fill((x, -1, -1), (x, -1, 1), "deepslate_tiles")
    fill((-6, -2, -10), (23, -2, -6), "dirt")
    fill((-6, -1, -10), (23, -1, -6), "water")
    for x, z in ((2, -7), (8, -8), (9, -7), (15, -9), (20, -6)):
        put(x, 0, z, "lily_pad")
    # Open-sided walkway, overhang, exposed pond edge, and small
    # light sources at different elevations for specular reflections.
    fill((-6, 5, 5), (22, 5, 11), "spruce_planks")
    fill((-6, 5, 4), (22, 5, 4), "dark_oak_slab[type=top]")
    fill((-6, 6, 6), (22, 6, 11), "dark_oak_slab")
    fill((-6, 0, 11), (22, 4, 11), "white_terracotta")
    for x in (-4, 1, 6, 11, 16, 21):
        for z in (6, 10):
            fill((x, 0, z), (x, 4, z), "stripped_dark_oak_log")
        fill((x, 4, 5), (x, 4, 11), "spruce_log[axis=z]")
        put(x, 3, 5, "lantern[hanging=true]")
        put(x, 0, -5, "mossy_stone_brick_wall")
        put(x, 1, -5, "lantern")
    # A doorway aligns with the channel. The elevated rim behind the
    # gate provides a dry vertical wall at a deliberately tall drop.
    for z in (-5, 4):
        fill((19, 0, z), (22, 3, z+1), "bricks")
    for z in (-3, 3):
        fill((20, 0, z), (20, 6, z), "stripped_mangrove_log")
        put(20, 4, z, "shroomlight")
    fill((20, 5, -5), (20, 5, 5), "mangrove_planks")
    fill((19, 7, -6), (21, 7, 6), "deepslate_tiles")
    for x in (1, 9, 17):
        fill((x, 0, -11), (x, 5, -11), "cherry_log")
        fill((x-2, 4, -13), (x+3, 6, -9), "cherry_leaves[persistent=true]")
        fill((x-1, 7, -12), (x+2, 7, -10), "cherry_leaves[persistent=true]")
    commands.extend(["gamerule doTileDrops true", "weather rain 10000"])
    shot("court", 12560, "1060.2 64.87 824.35 270 9", 16)
    commands.append("weather rain 10000")
    shot("lip", 10280, "1062.5 68.8 827.8 230 39", 7)
    shot("after", 23200, "1061.5 64.8 824.35 270 11", 7)
    return "\n".join(lines) + "\n"


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    args.output.parent.mkdir(exist_ok=True, parents=True)
    args.output.write_text(shots(), encoding="utf8", newline="\n")
