"""Bench transport option checks without Minecraft or a GPU."""

from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "tools" / "bench"))
import adaptive


class WaterVariants(unittest.TestCase):
    def test_override_only_reaches_the_chosen_jvm(self):
        for target in ("A", "B", None):
            for label in (0, "A", "B", "B", "A", 0):
                expected = {"SPECTRALGI_RECONNECT": "0"} if target == label else {}
                self.assertEqual(adaptive.options(label, target), expected)

    def test_no_cross_trial_state(self):
        adaptive.options("A", "A")["SPECTRALGI_RECONNECT"] = "1"
        self.assertEqual(adaptive.options("A", "A"), {"SPECTRALGI_RECONNECT": "0"})

    def test_record_the_actual_water_settings(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            f = root / "run.log"
            for disperse in (True, False):
                for target in ("A", "B"):
                    env = adaptive.options("A", target)
                    option = env.get("SPECTRALGI_RECONNECT", "default")
                    report = f"water-dispersion {str(disperse).lower()} reconnect-override {option}\n"
                    f.write_text("benchmark ...\n" + report, encoding="utf-8")
                    adaptive.verify_options(root, disperse, env)
                    with self.assertRaises(ValueError):
                        adaptive.verify_options(root, not disperse, env)
                    with self.assertRaises(ValueError):
                        adaptive.verify_options(root, disperse, adaptive.options("B", target))
                    for wrong in ("", report + report):
                        f.write_text(wrong, encoding="utf-8")
                        with self.assertRaises(ValueError):
                            adaptive.verify_options(root, disperse, env)


if __name__ == "__main__":
    unittest.main()
