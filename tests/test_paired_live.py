"""Replay report checks that do not require the game or a CUDA device."""
import contextlib
import csv
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest

from PIL import Image

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "tools" / "bench"))
import paired_live


class ReplayTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = root = Path(temp.name)
        inputs = {"cases": ["full"], "scenes": [{"name": "pier"}, {"name": "shelf"}],
                  "output_size": [16, 12], "frames": 12}
        (root / "inputs.json").write_text(json.dumps(inputs), encoding="utf-8")
        for tag, ms in zip(paired_live.ARMS, (20, 10, 20, 30)):
            arm = root / tag
            arm.mkdir()
            lines = []
            for i, name in enumerate(["shelf", "pier"] if tag.endswith("2") else ["pier", "shelf"]):
                w = ms + 1
                prefix = arm / f"{i:03d}"
                lines.append(f"SCAN,{name},full,0,8,6,783,5,320,{ms},{ms},{ms},{w},{w},75,100,1.0\n")
                calls = ["call,warmup,reported_gpu_ms,wall_ms\n"]
                calls.extend(f"{j},true,0,100\n" for j in range(4))
                calls.extend(f"{j},false,{ms},{w}\n" for j in range(4, 12))
                prefix.with_suffix(".csv").write_text("".join(calls), encoding="ascii")
                r = 24 if name == "pier" else 252
                g = 60 if tag.startswith("A") else 63
                Image.new("RGB", (16, 12), (r, g, 0)).save(prefix.with_suffix(".png"))
            (arm / "driver.log").write_text("Boot\n" + "".join(lines), encoding="utf-8")

    def test_reversed_arm_and_scene_order(self):
        with contextlib.redirect_stdout(io.StringIO()):
            pier, shelf = paired_live.report(self.root)
        for r in (pier, shelf):
            self.assertAlmostEqual(r["p50_change_percent"], -40)
            self.assertAlmostEqual(r["pair1_percent"], -50)
            self.assertAlmostEqual(r["pair2_percent"], -100/3)
            self.assertAlmostEqual(r["pair1_abs_mean"], 1)
            self.assertAlmostEqual(r["pair2_abs_mean"], 1)
            self.assertEqual(r["pair2_abs_max"], 3)
            self.assertEqual(r["A_repeat_abs_mean"], 0)
            self.assertEqual(r["B_repeat_abs_max"], 0)
            self.assertEqual(r["A_wall50"], 26)
        self.assertEqual(pier["A2_proof"], "A2/001.png")
        self.assertEqual(shelf["B2_proof"], "B2/000.png")

    def test_timer_tamper(self):
        p = self.root / "B1/001.csv"
        p.write_text(p.read_text().replace("false,10", "false,20"))
        with self.assertRaisesRegex(ValueError, "disagree"):
            paired_live.report(self.root)

    def test_missing_case(self):
        (self.root / "B2/driver.log").write_text("")
        with self.assertRaisesRegex(ValueError, "Missing"):
            paired_live.report(self.root)

    def test_mismatched_grade_buffer(self):
        Image.new("RGB", (4,4)).save(self.root / "A1/000.png")
        with self.assertRaisesRegex(ValueError, "Unexpected display"):
            paired_live.report(self.root)

    def test_unmatched_flags(self):
        p = self.root / "A2/driver.log"
        p.write_text(p.read_text().replace("783", "0"))
        with self.assertRaisesRegex(ValueError, "Unmatched settings"):
            paired_live.report(self.root)


    def test_geometry_bytes(self):
        materials = "[SpectralGI] Materials 1024x512 +0 rows, spec 500 normal 1200 dense 4194304 bytes, layout 43\n"
        inputs = json.loads((self.root / "inputs.json").read_text())
        inputs.update(compare_panels=True, builds={k:{"sha256":"match"} for k in "AB"})
        (self.root / "inputs.json").write_text(json.dumps(inputs))
        for arm in paired_live.ARMS:
            instances = 0 if arm.startswith("A") else 2
            src = []
            for sections in ([11, 13] if arm.endswith("1") else [13, 11]):
                src.append(materials)
                # Use only the last published build, after compaction.
                for gas in [300, 40]:
                    src.append(f"[SpectralGI] Panels instances={instances} faces={instances*7} models={instances//2} "
                               "descriptors=10 ias=20 opacity=30\n")
                    src.append(f"[SpectralGI] Geometry sections={sections} quads=50 gas={gas} saved=80\n")
            (self.root / arm / "allocations.log").write_text("".join(src))
        with contextlib.redirect_stdout(io.StringIO()):
            paired_live.report(self.root)
        with (self.root / "memory.csv").open() as table:
            records = list(csv.DictReader(table))
        self.assertEqual(len(records), 8)
        for row in records:
            self.assertEqual(int(row["geometry_bytes"]), 150)
            self.assertEqual(int(row["maps"]), 1700)
            self.assertEqual(int(row["builds"]), 2)
            self.assertEqual(int(row["sections"]), 11 if row["scene"] == "pier" else 13)
            self.assertEqual(int(row["instances"]), 0 if row["arm"].startswith("A") else 2)

    def test_geometry_incomplete(self):
        path = self.root / "bad.log"
        path.write_text("[SpectralGI] Materials 1024x128 +0 rows, spec 2 normal 2 dense 1048576 bytes, layout 0\n"
                        "[SpectralGI] Panels instances=2 faces=4 models=1 descriptors=2 ias=5 opacity=0\n")
        with self.assertRaisesRegex(ValueError, "Missing geometry"):
            paired_live.panel_allocations(path, ["one"])
        path.write_text("")
        with self.assertRaisesRegex(ValueError, "one material"):
            paired_live.panel_allocations(path, ["one"])


if __name__ == "__main__":
    unittest.main()
