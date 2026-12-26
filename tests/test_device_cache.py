"""No SDK or CUDA required. Run from any directory with Python 3.10+."""
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "tools"))
import device_cache as cache


class DeviceCacheTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        (self.root / "live").mkdir()
        (self.root / "walk.cu").write_text('#include "live/surface.h"\n', encoding="utf8")
        (self.root / "live/surface.h").write_text(
            '#if ENABLED\n# include "water.h"\n#endif\n#include <cuda.h>\n', encoding="utf8")
        (self.root / "water.h").write_text('#include "live/surface.h"\n', encoding="utf8")

    def signature(self, flags=("--std=c++17",), sdk=b"toolchain"):
        return cache.key("walk.cu", flags, cache.inputs(self.root, "walk.cu"), sdk)

    def test_transitive_dependencies(self):
        baseline = self.signature()
        self.assertIsNotNone(baseline)
        (self.root / "unrelated.cu").write_text("0", encoding="utf8")
        self.assertEqual(baseline, self.signature())
        self.assertNotEqual(baseline, self.signature(("--optix-ir",)))
        self.assertNotEqual(baseline, self.signature(sdk=b"new"))
        (self.root / "water.h").write_text("1", encoding="utf8")
        nested = self.signature()
        self.assertNotEqual(baseline, nested)
        (self.root / "live/water.h").write_text("2", encoding="utf8")
        self.assertNotEqual(nested, self.signature())

    def test_fails_closed(self):
        for src in ('#include MISSING\n', '#include "missing.h"\n', '#if __has_include("water.h")\n#endif'):
            (self.root / "walk.cu").write_text(src, encoding="utf8")
            self.assertIsNone(self.signature())

    def test_corrupt_or_stale_binary(self):
        slot = self.root / "cache" / "walk.bin"
        key = self.signature()
        self.assertIsNone(cache.read(slot, key))
        cache.write(slot, key, b"first")
        self.assertEqual(cache.read(slot, key), b"first")
        self.assertIsNone(cache.read(slot, self.signature(sdk=b"other")))
        slot.write_bytes(slot.read_bytes()[:-1] + b"X")
        self.assertIsNone(cache.read(slot, key))
        cache.write(slot, key, b"second")
        self.assertEqual(cache.read(slot, key), b"second")
        self.assertEqual(len(list(slot.parent.iterdir())), 1)


if __name__ == "__main__":
    unittest.main()
