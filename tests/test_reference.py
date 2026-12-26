"""Stationary and edited reference replays, checked without launching Minecraft."""
import contextlib
import csv
import io
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "tools" / "qa"))
import cabinet


class ReferenceTest(unittest.TestCase):
    def test_director_freezes_only_the_reference_pair(self):
        for edits in (False, True):
            meter, plain, restore = cabinet.reference_shots(edits)
            self.assertEqual(meter.count("run tick freeze\n"), 1)
            self.assertIn("wait 0.4\nrun tick freeze\n", meter)
            self.assertNotIn("run tick ", plain)
            self.assertIn("run tick unfreeze\n", restore)
            self.assertNotIn("set reference", restore)
            self.assertNotIn("cmd setblock", restore)
            for shot, x in [(meter, 1062), (plain, 1058)]:
                events = [s for s in shot.splitlines() if s.startswith("at ")]
                times = [float(s.split()[1]) for s in events]
                self.assertEqual(times, sorted(set(times)))
                edits_in_shot = [s for s in events if "cmd setblock" in s]
                self.assertEqual(len(edits_in_shot), 3 if edits else 0)
                if edits:
                    self.assertEqual([float(s.split()[1]) * 24 for s in edits_in_shot], [12, 36, 60])
                    self.assertTrue(all(f"setblock {x} 146" in s for s in edits_in_shot))
                    self.assertEqual([s.split(":")[-1] for s in edits_in_shot], ["air", "sea_lantern", "air"])

    def check(self, resets=(96,), edits=False, leak=False, wrong_gain=False, wrong_size=False):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for name in ("meter", "plain", "restore"):
                live = name == "restore"
                take = root / "out" / name
                take.mkdir(parents=True)
                with (take / "frames.csv").open("w", encoding="utf-8", newline="") as stream:
                    rows = csv.writer(stream)
                    rows.writerow(["frame", "transport", "reference_spp", "internal_width",
                                   "internal_height", "exposure"])
                    count = 108
                    for i in range(49 if live else 139):
                        count = 1 if i in resets else count + 1
                        transport = 3085 if live else 1061 if name == "meter" else 39
                        gain = .65 if 24 <= i < 72 else 1.3
                        rows.writerow([i, transport, int(leak) if live else count,
                                       960 if wrong_size and i == 37 else 1024, 576,
                                       1.3 if wrong_gain else gain])
            with contextlib.redirect_stdout(io.StringIO()):
                cabinet.check_reference(root, edits)

    def test_static_metering_and_ambient(self):
        self.check()
        with self.assertRaisesRegex(ValueError, "frame 96"):
            self.check(resets=())

    def test_unexpected_world_restart(self):
        for frame in (14, 50, 122):
            with self.assertRaisesRegex(ValueError, f"frame {frame} accumulated"):
                self.check(resets=(frame, 96))

    def test_async_edit_windows(self):
        for resets in [(36, 60, 96), (38, 63, 96), (47, 71, 96)]:
            self.check(resets, edits=True)

    def test_edits_must_arrive(self):
        for resets in [(96,), (48, 60, 96), (37, 96), (37, 72, 96)]:
            with self.assertRaisesRegex(ValueError, "missing restart"):
                self.check(resets, edits=True)

    def test_edits_cannot_excuse_spurious_or_repeated_restarts(self):
        for extra in (12, 24, 35, 38, 48, 59, 71, 72, 97):
            with self.assertRaisesRegex(ValueError, "accumulated"):
                self.check((37, 62, 96, extra), edits=True)

    def test_still_check_resolution_and_exposure(self):
        with self.assertRaisesRegex(ValueError, "resolution"):
            self.check((37, 61, 96), edits=True, wrong_size=True)
        with self.assertRaisesRegex(ValueError, "gain"):
            self.check(wrong_gain=True)

    def test_restoration_drops_reference(self):
        with self.assertRaisesRegex(ValueError, "leaked"):
            self.check(leak=True)


if __name__ == "__main__":
    unittest.main()
