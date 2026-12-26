"""Write a PromoQa script for a pool, a seven-block drop and a waterline traverse.

python tools/qa/waterfall.py <shots.txt>
Run the generated shots only in a disposable test world. The setup overwrites
terrain near (1067,134,826). Use sheet.sgscene and eyemd.sgscene with
CascadeCaptureTest. The natural river views need no setup (shots-river.txt).
"""
from argparse import ArgumentParser
from pathlib import Path


def pool():
    commands = ["tp @s 1055.3 137.55 826.5 270 6", "weather clear 10000", "gamerule doDaylightCycle false"]

    def fill(x, y, z, right, top, end, material):
        commands.append(f"fill {x} {y} {z} {right} {top} {end} minecraft:{material}")

    def block(x, y, z, material):
        commands.append(f"setblock {x} {y} {z} minecraft:{material}")

    fill(1045, 129, 807, 1082, 147, 844, "air")
    fill(1045, 129, 807, 1081, 134, 844, "stone")
    fill(1045, 135, 807, 1081, 135, 844, "moss_block")
    fill(1047, 131, 814, 1067, 147, 837, "air")
    fill(1047, 131, 814, 1067, 133, 837, "water")
    fill(1068, 131, 810, 1077, 139, 841, "tuff")
    fill(1069, 140, 810, 1076, 142, 841, "stone")
    fill(1070, 143, 810, 1075, 143, 841, "moss_block")
    cliffs = [(0, 1067, 141, "andesite"), (1, 1066, 142, "stone"), (2, 1064, 139, "tuff"),
              (4, 1065, 141, "andesite"), (6, 1062, 144, "stone"), (8, 1060, 137, "cobbled_deepslate"),
              (11, 1059, 138, "tuff")]
    shore = [(1, 1064, 134, 2), (2, 1062, 135, 1), (3, 1060, 134, 2), (6, 1058, 135, 3),
             (4, 1057, 134, 1), (1, 1053, 134, 1), (9, 1052, 136, 2)]
    for rim, direction in ((821, -1), (830, 1)):
        for i, x, y, material in cliffs:
            if direction > 0 and i > 1:
                x += i % 4 - 2
                y += i % 2 - 2
            z = rim + direction * i
            start, end = sorted((z, z + direction * 2))
            fill(x, 131, start, 1070, y, end, material)
            fill(x, y+1, start, 1069, y+1, end, "moss_block")
            if i:
                fill(x-1, y-1, z, x-1, y, z, "azalea_leaves[persistent=true]")
                fill(x-1, y-4, z, x-1, y-2, z, "cave_vines_plant")
                block(x-1, y-5, z, "cave_vines[berries=true]")
        for i, x, y, size in shore:
            x += direction
            y += int(direction > 0 and i == 3)
            z = rim + direction * i
            start, end = sorted((z, z + direction * size))
            fill(x, 131, start, x+size, y, end, "mossy_cobblestone")
            fill(x, y+1, start, x+size, y+1, end, "moss_carpet")
            if i in (2, 9):
                block(x, y+1, z, "lantern")
            if i in (4, 6):
                block(x, y+1, z, "flowering_azalea")

    fill(1068, 140, 822, 1072, 144, 829, "air")
    fill(1072, 140, 822, 1072, 142, 829, "cobbled_deepslate")
    fill(1068, 140, 822, 1071, 140, 829, "water")
    for z in (820, 831):
        fill(1067, 141, z, 1067, 145, z, "spruce_log")
        fill(1065, 146, z-2, 1069, 148, z+2, "spruce_leaves[persistent=true]")
        fill(1066, 149, z-1, 1068, 150, z+1, "spruce_leaves[persistent=true]")
    for z in (821, 830):
        block(1066, 142, z, "lantern")
    return ";".join(commands)


VIEWS = """falls|9300|tp @s 1056.5 135.8 826.5 269 2|8
sheet|9300|tp @s 1063.8 135.11 823.45 293 5|7
impact|9350|tp @s 1064.32 132.88 827.38 232 8|7
low|9350|tp @s 1065.84 132.59 825.75 270 7|7
rim|9350|tp @s 1066.35 132.46 823.08 317 1|7
eddy|9350|tp @s 1063.0 131.7 826.5 254 -23|7
dusk|12800|tp @s 1059.1 133.55 828.55 255 -3|7
eyehi|9350|weather clear 9000;tp @s 1064.7 132.34 825.44 270 4|8
eyemd|9350|tp @s 1064.7 132.27 825.44 270 4|6
eyelo|9350|tp @s 1064.7 132.20 825.44 270 4|6
eyedeep|9350|tp @s 1064.7 132.11 825.44 270 4|6
eyeback|9350|tp @s 1064.7 132.50 825.44 270 4|6
"""

if __name__ == "__main__":
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    warning = "# This setup overwrites terrain. Use only in a disposable world."
    args.output.write_text(f"{warning}\nstart|9400|{pool()}|12\n{VIEWS}", encoding="utf-8")
