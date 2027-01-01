"""Exercise the single-pack estimate without game classes or image decoders."""
import json
from pathlib import Path
import struct
import sys
import tempfile
import unittest
from zipfile import ZipFile, ZIP_DEFLATED
from zlib import crc32

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "tools/materials"))
import inspect_pack as pack


def png(w, h=None):
    # Deliberately stop at IHDR. The estimator has no reason to read IDAT.
    raw = pack.PNG + struct.pack(">II5B", w, h or w, 8, 6, 0, 0, 0)
    return raw + struct.pack(">I", crc32(raw[12:]))


BASE = "assets/minecraft/textures/block/"
MODELS = "assets/minecraft/models/block/"


class PackTests(unittest.TestCase):
    def write(self, items):
        scratch = tempfile.TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        path = Path(scratch.name)/"test pack.zip"
        with ZipFile(path, "x", compression=ZIP_DEFLATED) as z:
            z.writestr("pack.mcmeta", '{"pack":{"pack_format":34,"description":"test"}}')
            for key, value in items.items():
                if key.endswith(".png") and isinstance(value, int):
                    value = png(value)
                if isinstance(value, dict):
                    value = json.dumps(value)
                z.writestr(key, value)
        return path

    def test_threshold(self):
        for size in (256, 512, 1024):
            n = (32 << 20) // (size*size)
            tiles = {BASE+f"plant/{i}.png":size for i in range(n-1)}
            self.assertFalse(pack.inspect(self.write(tiles))["proxy"])
            tiles[BASE+"sky.png"] = size
            tiles[BASE+"native.png"] = 128
            path = self.write(tiles)
            before = path.read_bytes()
            r = pack.inspect(path)
            self.assertTrue(r["proxy"])
            self.assertEqual(r["eligible"], {size:n})
            self.assertEqual(r["stitch_bytes"], (n+1)*128*128*4)
            self.assertEqual(r["eligible_triplet_bytes"], 384*pack.MIB)
            self.assertFalse(pack.inspect(path, 0)["proxy"])
            self.assertEqual(before, path.read_bytes())

    def test_companions(self):
        items = {BASE+"a"+suffix+".png":512 for suffix in ["", "_s", "_n"]}
        items[BASE+"b_n.png"] = 256
        self.assertEqual(pack.inspect(self.write(items))["companions_removed"], 2)
        items[MODELS+"tile.json"] = {"custom": [{"sprite": "block/a_s"}]}
        path = self.write(items)
        r = pack.inspect(path)
        self.assertEqual(r["eligible"], {256:1, 512:2})
        self.assertEqual(r["model_references"], ["minecraft:block/a_s"])
        self.assertEqual(pack.inspect(path, keep=True)["companions_removed"], 0)
        # Malformed model data must never hide a possible dynamic reference.
        items[MODELS+"broken.json"] = "{"
        self.assertEqual(pack.inspect(self.write(items))["companions_removed"], 0)

    def test_animation(self):
        def make(side, spec):
            path = BASE+"reed.png"
            return pack.inspect(self.write({path:side, path+".mcmeta":{"animation":spec}}), 96)
        for meta in ({}, {"width":1024}, {"frames":[0]}, {"frames":[{"index":0,"time":7}]}):
            self.assertTrue(make(1024, meta)["proxy"])
        for meta in ({"frames":[0, 0]}, {"width":512}, {"height":512, "frames":[0]}):
            r = make(1024, meta)
            self.assertFalse(r["proxy"])
            self.assertEqual(len(r["animated"]), 1)
        r = make(4096, {"width":1024, "height":1024, "frames":[0, 15]})
        self.assertEqual(r["rgba_source_bytes"], 64*pack.MIB)
        self.assertEqual(r["frame_bytes"], 4*pack.MIB)
        self.assertEqual(make(png(128, 512), {})["frame_bytes"], 4*128*128)
        for meta in ({"width":3}, {"height":0}, {"frames":[1]}, {"frames":[{"index":0, "time":0}]}):
            r = make(1024, meta)
            self.assertFalse(r["proxy"])
            self.assertTrue(r["warnings"])

    def test_shape(self):
        path = self.write({
            MODELS+"oak_leaves.json":{"parent":"garden:block/tree"},
            "assets/garden/models/block/tree.json":{"elements":[{}, {}, {}, {}]},
            MODELS+"pine.json":{"parent":"block/pine"},
            "assets/minecraft/blockstates/oak_leaves.json":{"multipart":[
                {"apply":[{"model":"block/oak_leaves","y":90},{"model":"block/oak_leaves"}]},
                {"apply":{"model":"block/pine"}},{"apply":{"model":"block/extra"}}]},
            "assets/minecraft/blockstates/wall.json":{"variants":{"":{"model":"block/stone"}}}
        })
        r = pack.inspect(path)
        self.assertEqual(r["leaf_overrides"]["minecraft:block/oak_leaves"]["max_elements"], 4)
        self.assertEqual(len(r["leaf_states"]), 1)
        shape = r["leaf_states"]["minecraft:oak_leaves"]
        self.assertEqual((shape["models"], shape["resolved"], shape["max_elements"]), (3, 1, 4))
        self.assertEqual(shape["external_or_invalid"], ["minecraft:block/extra","minecraft:block/pine"])

    def test_layout(self):
        full = {1024:299}
        for budget, slots in ((1, 0), (47, 0), (48, 4), (95, 4), (96, 8), (240, 20)):
            r = pack.capacity(full, budget, (4096, 2048))
            self.assertEqual(r["slots"], slots)
            self.assertEqual(r["reserved_bytes"], slots*12*pack.MIB)
        r = pack.capacity({1024:1, 512:1, 256:1}, 48, (4096, 2048))
        self.assertEqual((r["unit"], r["slots"], r["row_bytes"]), (256, 32, 48*pack.MIB))
        self.assertEqual(r["reserved_bytes"], r["row_bytes"])
        # Entity rows and the atlas dimensions can veto a large pool.
        for dim in ((16384, 15360), (2048, 32256), (512, 256), (1024, 1000)):
            self.assertEqual(pack.capacity(full, 1536, dim)["slots"], 0)
        with self.assertRaises(ValueError):
            pack.capacity(full, 32, (32768, 10240))

    def test_compare(self):
        path = self.write({BASE+"a.png":1024, BASE+"b.png":1024})
        log = path.with_suffix(".log")
        created = "Created: 1024x512x2 minecraft:textures/atlas/blocks.png-atlas\n"
        log.write_text("Created: 4096x4096x2 minecraft:textures/atlas/blocks.png-atlas\n"
                       "Block detail: 9 sources, 4 tiles of 1024 px, 48 MiB capacity\n"
                       "Chat text should not appear in the output\n"+created+
                       "Block detail: 2 sources, 2 tiles of 1024 px, 24 MiB capacity\n")
        r = pack.inspect(path, 48, log=log)
        self.assertFalse(r["warnings"])
        self.assertEqual(r["observed_pool"]["slots"], 2)
        self.assertNotIn("Chat", str(r))
        self.assertTrue(pack.inspect(path, 0, log=log)["warnings"])
        with log.open("a") as out:
            out.write(created)
        self.assertIsNone(pack.inspect(path, 48, log=log)["observed_pool"])
        with self.assertRaises(ValueError):
            pack.inspect(path, 48, atlas=(1024, 512), log=log)

    def test_invalid(self):
        for data in (b"", b"Bad", png(512)[:-1]+b"\x28", png(0)):
            with self.assertRaises(ValueError):
                pack.inspect(self.write({BASE+"a.png":data}))
        with self.assertRaises(ValueError):
            pack.inspect(self.write({}), 1537)
        path = self.write({BASE+"atlas.png":png(32768)})
        self.assertTrue(any("limit" in s for s in pack.inspect(path)["warnings"]))


if __name__ == "__main__":
    unittest.main()
