"""Read-only region test with the Minecraft libraries used for the build."""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile
import zipfile
import zlib

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
import sgienv


def utf(text):
    data = text.encode("ascii")
    return struct.pack(">H", len(data)) + data


def tag(kind, name, data):
    return bytes([kind]) + utf(name) + data


def items(kind, data):
    return struct.pack(">Bi", kind, len(data)) + b"".join(data)


def words(bits, values):
    per = 64 // bits
    packed = [sum(v << (i * bits) for i, v in enumerate(values[j:j + per]))
              for j in range(0, len(values), per)]
    return struct.pack(">i", len(packed)) + b"".join(struct.pack(">Q", v) for v in packed)


def chunk(x, z, status="full"):
    """Negative chunk coordinates, non-power-of-two sizes, padding at both array boundaries."""
    heights = [125 + i % 3 for i in range(256)]
    block = [0] * 4096
    for i, h in enumerate(heights):
        block[((h - 1) & 15)*256 + i] = 16 if i % 5 else 1
        if i % 5:
            block[((h - 2) & 15)*256 + i] = 16
        for y in range(h, 128):
            block[(y & 15)*256 + i] = 17
    # Two depths straddle the probe limit and cross a section. An air
    # gap and an invalid palette index both leave the bottom unresolved.
    below = [0] * 4096
    for i, depth in [(11, 24), (22, 25)]:
        for y in range(heights[i]-depth, heights[i]):
            (block if y >= 112 else below)[(y & 15)*256 + i] = 16
    for i, material in [(33, 17), (44, 31), (66, 18), (77, 19), (88, 0)]:
        block[((heights[i]-2) & 15)*256 + i] = material
    names = ["stone", "sand"] + ["granite"]*14 + ["water", "air", "seagrass", "kelp_plant"]
    palette = items(10, [tag(8, "Name", utf("minecraft:" + k)) + b"\0" for k in names])
    states = tag(9, "palette", palette) + tag(12, "data", words(5, block)) + b"\0"
    names = ["plains", "desert", "forest"]
    biome = tag(9, "palette", items(8, [utf("minecraft:" + k) for k in names]))
    biome += tag(12, "data", words(2, [i % 3 for i in range(64)])) + b"\0"
    section = tag(1, "Y", b"\3") + tag(10, "block_states", states) + tag(10, "biomes", biome) + b"\0"
    # High and low decks over known ground have a separate roof. Only
    # the last deck, over an unknown section, must stay a single surface.
    states = tag(9, "palette", palette) + tag(12, "data", words(5, below)) + b"\0"
    layers = [section, tag(1, "Y", b"\2") + tag(10, "block_states", states) + b"\0"]
    surface = heights[:]
    for y, columns in [(4, [1]), (5, range(0, 256, 11)), (7, [2])]:
        deck = [17] * 4096
        for i in columns:
            deck[i] = 2
            surface[i] = 16 * (y + 4) + 1
        states = tag(9, "palette", palette) + tag(12, "data", words(5, deck)) + b"\0"
        layers.append(tag(1, "Y", bytes([y])) + tag(10, "block_states", states)
                      + tag(10, "biomes", biome) + b"\0")
    maps = tag(12, "MOTION_BLOCKING", words(9, surface))
    # A solid deck is itself the highest movement-blocking block. Its
    # ocean-floor map cannot supply the bottom of the water below it.
    ocean = [surface[i] if surface[i] != h or i % 5 == 0 else h - 2 for i, h in enumerate(heights)]
    maps += tag(12, "OCEAN_FLOOR", words(9, ocean)) + b"\0"
    nbt = tag(3, "xPos", struct.pack(">i", x)) + tag(3, "zPos", struct.pack(">i", z))
    nbt += tag(8, "Status", utf("minecraft:" + status)) + tag(10, "Heightmaps", maps)
    nbt += tag(9, "sections", items(10, layers)) + b"\0"
    return zlib.compress(tag(10, "", nbt))


def fixture(region):
    region.mkdir()
    data = bytearray(7 * 4096)
    cases = [(2, chunk(-1, -1)), (2, chunk(-1, -1)),  # wrong x for the second slot
             (2, chunk(-3, -1, "structure_starts")), (130, b""), (2, b"broken")]
    for i, (codec, payload) in enumerate(cases):
        start = (i + 2) * 4096
        struct.pack_into(">I", data, (1023-i) * 4, (i+2)*256 + 1)
        struct.pack_into(">iB", data, start, len(payload)+1, codec)
        data[start+5:start+5+len(payload)] = payload
    (region / "r.-1.-1.mca").write_bytes(data)


def digest(folder):
    return {p.name: hashlib.sha256(p.read_bytes()).digest() for p in folder.iterdir()}


def run(args):
    cache = sgienv.deps() / "java"
    source = sgienv.REPO / "src/main/java/dev/spectralgi"
    libs = sorted(p for p in (sgienv.instance() / "runtime/libraries").rglob("*.jar")
                  if "natives-" not in p.name and not p.name.startswith("intermediary-"))
    names = ["TerrainColor", "TerrainCodec", "HorizonTile", "DistantTile", "DistantMesh",
             "RegionChunkReader", "TerrainArchive", "StoredSurface"]
    javac, java = (str(sgienv.jdk() / "bin" / tool) if sgienv.jdk() else shutil.which(tool)
                   for tool in ("javac", "java"))
    with tempfile.TemporaryDirectory(prefix="sgi-archive-") as tmp:
        root = Path(tmp)
        classes = root / "classes"
        named = cache / "mc-named.jar"
        cp = os.pathsep.join(map(str, [named, *libs]))
        subprocess.run([javac, "-proc:none", "--release", "21", "-cp", cp, "-d", classes,
                        *(source / f"{s}.java" for s in names), Path(__file__).with_name("ArchiveTest.java").resolve()],
                       cwd=root, check=True)
        # Named jars can put anonymous NBT switch helpers into a different
        # Java package from their owner. Run against production names.
        with zipfile.ZipFile(root / "dev.jar", "w") as f:
            for p in classes.rglob("*.class"):
                f.write(p, p.relative_to(classes))
        subprocess.run([java, "-jar", cache / "remapper.jar", "dev.jar", "test.jar",
                        cache / "yarn.tiny", "named", "intermediary", named, "--ignoreConflicts"],
                       cwd=root, check=True)
        cp = os.pathsep.join(map(str, ["test.jar", cache / "mc-inter.jar", *libs]))
        cmd = [java, "--enable-native-access=ALL-UNNAMED", "-cp", cp, "dev.spectralgi.ArchiveTest"]
        test = root / "region"
        fixture(test)
        before = digest(test)
        subprocess.run([*cmd, test, "-1", "-1", "16", "1", "fixture"], cwd=root, check=True)
        if before != digest(test):
            raise AssertionError("region modified")
        if args.region:
            subprocess.run([*cmd, args.region.resolve(), *map(str, args.chunk), str(args.radius), str(args.minimum)],
                           cwd=root, check=True)
        print("PASS stored surfaces and read-only region access")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--region", type=Path, help="optional disposable Overworld region folder")
    parser.add_argument("--chunk", nargs=2, type=int, default=(61, 52))
    parser.add_argument("--radius", type=int, choices=range(1, 97), default=64, metavar="1..96")
    parser.add_argument("--minimum", type=int, default=1)
    run(parser.parse_args())
