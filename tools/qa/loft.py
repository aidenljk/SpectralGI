"""Prepare a fabric and mixed-light fixture on the disposable coast QA world."""
from argparse import ArgumentParser
from pathlib import Path


def shots():
    lines, commands = [], []

    def block(x, y, z, name):
        commands.append(f"setblock {1056+x} {145+y} {816+z} minecraft:{name}")

    def fill(x, y, z, u, v, w, name):
        lo, hi = f"{1056+x} {145+y} {816+z}", f"{1056+u} {145+v} {816+w}"
        commands.append(f"fill {lo} {hi} minecraft:{name}")

    def shot(name, time, pose, seconds=6):
        commands.append(f"tp @s {pose}")
        lines.append(f"{name}|{time}|{';'.join(commands)}|{seconds}")
        commands.clear()

    commands.extend(["gamerule randomTickSpeed 0", "gamerule doFireTick false"])
    shot("arrival", 3400, "1060 146 824.5 270 8", 5)
    fill(-5, -3, -1, 20, 14, 17, "air")
    fill(-2, -2, 0, 17, -2, 16, "dark_oak_planks")
    fill(-2, -1, 0, 17, -1, 16, "spruce_planks")
    for x in (-1, 2, 8, 14, 16):
        fill(x, -1, 1, x, -1, 15, "stripped_spruce_log[axis=z]")
    for z in (1, 15):
        fill(-2, -1, z, 17, -1, z, "stripped_dark_oak_log[axis=x]")

    # Open west end. The late sun grazes the carpet.
    fill(15, 0, 1, 15, 7, 15, "brown_terracotta")
    for z in (1, 15):
        fill(3, 0, z, 15, 0, z, "spruce_planks")
        fill(3, 1, z, 15, 6, z, "white_terracotta")
        for x in (5, 11):
            fill(x, 1, z, x+2, 5, z, "glass")
    fill(2, 7, 1, 17, 7, 15, "dark_oak_planks")
    for x in (3, 9, 14):
        for z in (1, 15):
            fill(x, 0, z, x, 6, z, "stripped_dark_oak_log")
        fill(x, 6, 1, x, 6, 15, "stripped_spruce_log[axis=z]")
        for z, face in [(2, "north"), (14, "south")]:
            block(x, 5, z, f"spruce_stairs[half=top,facing={face}]")
    for z in (4, 12):
        fill(14, 0, z, 14, 6, z, "stripped_dark_oak_log")
    fill(15, 1, 5, 15, 5, 11, "bookshelf")
    for y in (0, 3, 6):
        fill(14, y, 5, 14, y, 11, "spruce_slab[type=top]")
    for z in (4, 8, 12):
        fill(13, 4, z, 13, 6, z, "chain")
        block(13, 3, z, "lantern[hanging=true]")
    for z in (3, 13):
        fill(6, 4, z, 6, 6, z, "chain")
        block(6, 3, z, "lantern[hanging=true]")
        block(4, 0, z, "flower_pot")
        fill(8, 0, z, 9, 0, z, "barrel[facing=up]")
        block(9, 1, z, "potted_azalea_bush")
        block(8, 1, z, "lantern")
    fill(12, 0, 3, 13, 1, 4, "loom[facing=west]")
    fill(12, 0, 12, 13, 2, 13, "bookshelf")

    fill(4, 0, 5, 11, 0, 11, "red_carpet")
    for z in (5, 11):
        fill(4, 0, z, 11, 0, z, "blue_carpet")
    for z in (6, 10):
        fill(4, 0, z, 11, 0, z, "orange_carpet")
    for x in (4, 11):
        fill(x, 0, 6, x, 0, 10, "blue_carpet")
    for x in (5, 10):
        for z in (6, 10):
            block(x, 0, z, "white_carpet")
    for x in (6, 9):
        block(x, 0, 8, "yellow_carpet")
    fill(7, 0, 7, 8, 0, 9, "white_carpet")
    fill(7, 0, 8, 8, 0, 8, "cyan_carpet")
    for z in (3, 4, 12, 13):
        wood = "spruce" if z in (3, 13) else "dark_oak"
        face = "south" if z >= 12 else "north"
        fill(5, 0, z, 7, 0, z, f"{wood}_stairs[facing={face}]")

    for stack in [
        (10, 5, "cyan", "white"), (10, 6, "blue"), (10, 10, "white"), (10, 11, "brown", "red"),
        (11, 5, "white", "orange", "red"), (11, 6, "red", "cyan"), (11, 10, "blue", "gray"),
        (11, 11, "red", "white", "cyan")
    ]:
        x, z, *colours = stack
        for y, colour in enumerate(colours):
            block(x, y, z, f"{colour}_wool")
    for x, y, z, prop in [(10, 1, 6, "lantern"), (10, 1, 10, "potted_blue_orchid"),
                          (11, 2, 10, "lantern"), (11, 2, 6, "potted_poppy")]:
        block(x, y, z, prop)
    fill(12, 0, 7, 12, 0, 9, "dark_oak_slab[type=top]")
    block(12, 1, 7, "potted_fern")
    block(12, 1, 9, "lantern")

    shot("loft", 10100, "1059.23 145.39 824.5 270 9", 9)
    shot("weave", 10370, "1060.17 144.12 824.96 266 1")
    shot("spool", 9740, "1064.51 145.28 824.54 227 11")
    shot("sunrise", 1850, "1065.16 144.42 824.42 90 10")
    shot("hearth", 15490, "1063.88 144.6 823.8 308 5", 7)
    return "\n".join(lines) + "\n"


if __name__ == "__main__":
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--commands", type=Path, help="Write just the construction for Showcase.java compare")
    args = parser.parse_args()
    args.output.parent.mkdir(exist_ok=True, parents=True)
    script = shots()
    args.output.write_text(script, encoding="utf8", newline="\n")
    if args.commands is not None:
        build = script.splitlines()[1].split("|")[2].split(";")
        args.commands.parent.mkdir(exist_ok=True, parents=True)
        args.commands.write_text("".join(line + "\n" for line in build if line.startswith(("fill ", "setblock "))),
                                 encoding="utf8", newline="\n")
