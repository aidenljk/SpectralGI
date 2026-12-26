"""Numerical checks of paired raw-film reports without a GPU."""
from pathlib import Path
import contextlib
import io
import math
import tempfile
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "tools" / "bench"))
import noise
import packets


def group(arm, start, frames):
    return {"arm": arm, "measurements": [
        {"start": start, "runs": len(values), "frames": values} for values in frames
    ]}


class PairedEnergyTest(unittest.TestCase):
    def setUp(self):
        # Identical large variation across arms should cancel. The second
        # pair reverses execution order but retains the sign of the change.
        self.data = {"scenes": ["first", "second"], "runs": [
            group("A", 3, [[1, 1000], [0, 3000]]),
            group("B", 3, [[2, 1003], [3, 3003]]),
            group("B", 5, [[3, 1005], [5, 3005]]),
            group("A", 5, [[2, 1002], [2, 3002]]),
        ]}

    def test_signed_se(self):
        first, second = packets.paired_energy(self.data)
        self.assertEqual(first["pairs"], 4)
        self.assertEqual(first["delta"], 2)
        self.assertAlmostEqual(first["se"], 1 / math.sqrt(3))
        self.assertEqual(second, {"pairs": 4, "delta": 3, "se": 0})

    def test_incomplete_pair(self):
        self.data["runs"][1]["measurements"][1]["frames"].pop()
        self.assertRaises(ValueError, packets.paired_energy, self.data)

    def test_seed_mismatch(self):
        self.data["runs"][0]["measurements"][0]["start"] += 1
        self.assertRaises(ValueError, packets.paired_energy, self.data)

    def test_repeated_seed(self):
        for run in self.data["runs"][2:]:
            run["measurements"][0]["start"] -= 1
        self.assertRaises(ValueError, packets.paired_energy, self.data)

    def test_order(self):
        self.data["runs"].reverse()
        self.assertRaises(ValueError, packets.paired_energy, self.data)
        self.data["runs"][0]["arm"] = "B"
        self.assertRaises(ValueError, packets.paired_energy, self.data)


class IntervalTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.a = Path(folder.name) / "before.txt"
        self.b = Path(folder.name) / "after.txt"
        self.text = ("# 256 frames at 32x24, flags 37, 5 bounces\n"
                     "# skip 128\n# region 0,1,20,16\n"
                     "frames,mean_Y,var_Y,var_RGB,rel_Y,rel_RGB,rel_RGB_p95\n"
                     "# test.sgscene\n" + "".join(f"{n},1,2,4,8,10,11\n" for n in (1, 2, 4, 8)))
        self.time = "# gpu_ms mean 8 p50 7 p95 12\n"
        self.a.write_text(self.text + self.time)

    def test_interval(self):
        self.b.write_text(self.text.replace("skip 128", "skip 256") + self.time)
        self.assertRaisesRegex(ValueError, "skip", noise.compare, self.a, self.b)
        self.b.write_text(self.text.replace("flags 37", "flags 13") + self.time)
        self.assertRaisesRegex(ValueError, "flags", noise.compare, self.a, self.b)

    def test_timings(self):
        timings = {}
        noise.read(self.a, timings)
        self.assertEqual(timings, {"test.sgscene": (8, 7, 12)})
        for row in (self.time + self.time, self.time.replace("7", "13"), self.time.replace("8", "nan")):
            self.b.write_text(self.text + row)
            self.assertRaises(ValueError, noise.read, self.b)
        self.b.write_text(self.text.replace(",4,8,10,", ",1,8,5,") + self.time.replace("mean 8", "mean 12"))
        with contextlib.redirect_stdout(io.StringIO()) as output:
            noise.compare(self.a, self.b)
        self.assertIn(["1.5", "1", "1", "0.375", "0.75", "test.sgscene"],
                      [line.split() for line in output.getvalue().splitlines()])

if __name__ == "__main__":
    unittest.main()
