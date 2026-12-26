"""Emit a deterministic optical test scene for shots.ps1 on the disposable coast world."""
from argparse import ArgumentParser
from pathlib import Path


def shots():
    lines, commands = [], []

    def fill(x0, y0, z0, x1, y1, z1, name):
        commands.append(f"fill {x0} {y0} {z0} {x1} {y1} {z1} minecraft:{name}")

    def block(x, y, z, name):
        commands.append(f"setblock {x} {y} {z} minecraft:{name}")

    def shot(name, time, pose, seconds=6):
        commands.append(f"tp @s {pose}")
        lines.append(f"{name}|{time}|{';'.join(commands)}|{seconds}")
        commands.clear()

    # Spectator eye is above the feet. Teleport before building to load the chunks.
    commands.extend(["gamerule randomTickSpeed 0", "gamerule doFireTick false"])
    shot("approach", 3400, "1058.5 146 825.5 270 8")
    fill(1051, 140, 813, 1076, 159, 837, "air")
    fill(1053, 142, 815, 1074, 144, 835, "tuff_bricks")
    fill(1054, 144, 816, 1073, 144, 834, "spruce_planks")
    fill(1054, 144, 824, 1072, 144, 826, "calcite")
    for x in range(1056, 1073, 3):
        block(x, 144, 825, "yellow_terracotta")
    for side in (-1, 1):
        def z(d):
            return 825+side*d

        # Two low reflecting channels. The bottoms use different spectral references.
        fill(1056, 143, z(2), 1070, 143, z(3), "sand" if side < 0 else "quartz_bricks")
        fill(1056, 144, z(2), 1070, 144, z(3), "water")
        fill(1054, 145, z(4), 1071, 145, z(5), "bricks")
        fill(1054, 145, z(5), 1071, 145, z(5), "grass_block")
        fill(1054, 145, z(6), 1071, 145, z(6), "polished_basalt[axis=x]")
        fill(1054, 145, z(7), 1071, 146, z(7), "bricks")
        fill(1054, 147, z(7), 1071, 152, z(7), "glass")
        fill(1054, 153, z(7), 1071, 153, z(7), "stripped_spruce_log[axis=x]")
        for i, x in enumerate(range(1055, 1072)):
            flower = ("poppy", "pink_tulip", "short_grass", "orange_tulip", "dandelion")[i % 5]
            block(x, 146, z(5), flower)
            if i % 4 == 3:
                block(x, 146, z(4), "lantern")
                fill(x, 146, z(6), x, 150, z(6), "spruce_log")
                fill(x-1, 149, z(6), x+1, 150, z(5), "oak_leaves[persistent=true]")
                fill(x, 151, z(5), x, 151, z(6), "oak_leaves[persistent=true]")
                fill(x, 145, z(7), x, 153, z(7), "stripped_spruce_log")
            elif i % 4 == 1:
                block(x, 146, z(4), "potted_"+("poppy" if side < 0 else "pink_tulip"))
            else:
                block(x, 146, z(6), "spruce_leaves[persistent=true]")

    # Skylight and ribs, with lamps over the water. Keep the full height of the
    # flower beds visible from both detail cameras, and a bright eastern window.
    fill(1054, 153, 819, 1072, 153, 831, "glass")
    for x in (1054, 1058, 1062, 1066, 1070):
        fill(x, 152, 819, x, 152, 831, "stripped_spruce_log[axis=z]")
        for zz in (822, 828):
            fill(x, 150, zz, x, 151, zz, "chain[axis=y]")
            block(x, 149, zz, "lantern[hanging=true]")
    fill(1072, 145, 818, 1072, 153, 832, "bricks")
    fill(1072, 146, 821, 1072, 150, 829, "glass")
    fill(1072, 151, 822, 1072, 151, 828, "glass")
    fill(1072, 152, 824, 1072, 152, 826, "glass")
    for zz in (820, 824, 826, 830):
        fill(1072, 145, zz, 1072, 151, zz, "stripped_spruce_log")
    fill(1068, 145, 824, 1070, 145, 826, "polished_blackstone_bricks")
    for i, name in enumerate(("lapis_block", "raw_gold_block", "quartz_pillar")):
        block(1069, 146, 824+i, name)
    block(1069, 147, 825, "lantern")
    shot("garden", 3350, "1058.55 145.7 825.5 270 4", 9)
    shot("flowers", 2460, "1061.27 145.35 823.12 231 9")
    shot("dusk", 11220, "1063.13 145.32 826.1 299 5")
    shot("night", 15700, "1058.55 145.7 825.5 270 4")
    return "\n".join(lines)+"\n"


if __name__ == "__main__":
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("list", type=Path, help="Output shot list for a throwaway QA save")
    args = parser.parse_args()
    args.list.write_text(shots(), encoding="utf-8", newline="\n")
