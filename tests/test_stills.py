"""No JVM or GPU needed. Simulate the public Headless photo contract."""
import contextlib
import gzip
import io
import struct
import json
from pathlib import Path
import sys
import tempfile
import types
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "tools"))
import stills


class StillsTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.base = Path(self.temp.name)
        (self.base / "local.jar").write_bytes(b"renderer")
        (self.base / "pier.sgscene").write_bytes(b"pier")
        self.plan = self.base / "day.json"
        self.root = self.base / "day-output"
        self.data = dict(version=1, jar="local.jar", reserveGiB=0,
                         defaults={"samples": 64, "size": "128x72", "output": "png"},
                         shots=[{"name": "blue", "scene": "pier.sgscene"},
                                {"name": "gold", "scene": "pier.sgscene", "options": {"samples": 128}}])
        self.write()
        self.calls = []

    def write(self):
        self.plan.write_text(json.dumps(self.data), encoding="utf-8")

    def command(self, action, renderer=None):
        output = io.StringIO()
        with patch.object(sys, "argv", ["stills.py", str(self.plan), action]), \
                patch.object(stills.subprocess, "run", side_effect=renderer or self.complete), \
                contextlib.redirect_stdout(output):
            stills.main()
        return output.getvalue()

    def fake(self, cmd, *, cwd, stdout, partial=False, **kwargs):
        take = cmd[cmd.index("photo") + 2]
        self.calls.append((take, cmd))
        folder = stills.render_dir(cwd, take)
        folder.mkdir(parents=True, exist_ok=False)
        samples = 16 if partial else int(cmd[cmd.index("--samples") + 1])
        if partial:
            (folder / "checkpoint.bin").write_bytes(b"film")
            (cwd / stills.PAUSE).touch()
            stdout.write(f"{stills.PAUSED}{take} samples={samples}\n".encode())
        (folder / "final.png").write_bytes(b"image")
        (folder / "render.txt").write_text(f"gpu_iterations={samples}\nresolution=128x72\n")
        return types.SimpleNamespace(returncode=0)

    def complete(self, cmd, **kwargs):
        return self.fake(cmd, **kwargs)

    def pause(self, cmd, **kwargs):
        return self.fake(cmd, partial=True, **kwargs)

    def test_contact_sheet(self):
        self.data["gallery"] = "en"
        self.data["shots"][0].update(title="Lake & sky", caption="<script>test</script>")
        self.write()
        self.command("run", self.pause)
        page = self.root / "index.html"
        initial = page.read_text(encoding="utf-8")
        self.assertIn("0 / 2 finished", initial)
        self.assertNotIn("blue-001/final.png", initial)
        self.command("resume")
        done = page.read_text(encoding="utf-8")
        self.assertIn("Lake &amp; sky", done)
        self.assertIn("&lt;script&gt;", done)
        self.assertNotIn("<script>", done)
        self.assertIn("blue-002/final.png", done)
        self.assertNotIn("blue-001/final.png", done)
        self.assertIn("2 / 2 finished", done)
        self.assertNotIn(str(self.base), done)
        self.assertNotIn("beauty.exr", done)
        self.assertFalse((self.root / "index.html.new").exists())

    def test_live_proof(self):
        self.data["gallery"] = "zh"
        self.write()

        def inspect(cmd, **kwargs):
            self.assertIn("-Dspectralgi.stillPreview=true", cmd[:cmd.index("dev.spectralgi.Headless")])
            page = (self.root / "index.html").read_text(encoding="utf-8")
            take = cmd[cmd.index("photo") + 2]
            self.assertIn(take + "/preview.png", page)
            self.assertNotIn(take + "/final.png", page)
            self.assertIn("30", page)
            return self.complete(cmd, **kwargs)

        self.command("run", inspect)
        done = (self.root / "index.html").read_text(encoding="utf-8")
        self.assertNotIn("/preview.png", done)
        self.assertIn("blue-001/final.png", done)

    def test_no_preview_by_default(self):
        self.command("run")
        for _, cmd in self.calls:
            self.assertNotIn("-Dspectralgi.stillPreview=true", cmd)

    def test_live_proof_exr(self):
        self.data["gallery"] = "en"
        self.data["defaults"]["output"] = "exr"
        self.write()

        def capture(cmd, **kwargs):
            self.assertNotIn("-Dspectralgi.stillPreview=true", cmd)
            self.assertNotIn("/preview.png", (self.root / "index.html").read_text(encoding="utf-8"))
            result = self.complete(cmd, **kwargs)
            for layer in ("beauty", "albedo", "normal"):
                (stills.render_dir(self.root, self.calls[-1][0]) / (layer + ".exr")).write_bytes(b"exr")
            return result

        self.command("run", capture)

    def test_unavailable_gallery(self):
        self.data["gallery"] = "zh"
        self.write()
        errors = io.StringIO()
        with patch("stills_gallery.write", side_effect=OSError("busy")), contextlib.redirect_stderr(errors):
            self.command("run")
        self.assertIn("busy", errors.getvalue())
        self.assertEqual(len(self.calls), 2)
        self.command("run")
        self.assertEqual(len(self.calls), 2)
        self.assertIn('lang="zh-CN"', (self.root / "index.html").read_text(encoding="utf-8"))

    def test_invalid_gallery(self):
        self.data["gallery"] = "de"
        self.write()
        with self.assertRaises(ValueError):
            self.command("check")
        self.data["gallery"] = "en"
        self.data["shots"][0]["title"] = ["not a title"]
        self.write()
        with self.assertRaises(ValueError):
            self.command("check")

    def test_pause_before_first(self):
        self.assertIn("not started", self.command("status"))
        self.command("pause")
        self.assertIn("pause requested", self.command("status"))
        self.command("run")
        self.assertEqual(self.calls, [])
        self.command("resume")
        self.assertEqual(len(self.calls), 2)
        self.assertIn("-Dspectralgi.serialStills=true", self.calls[0][1])

    def test_auxiliary_samples(self):
        opts = {"device": "both", "samples": 12, "output": "png"}
        (self.base / "render.txt").write_text("gpu_iterations=8\ncpu_iterations=19\n")
        (self.base / "final.png").write_bytes(b"film")
        self.assertIsNone(stills.read_report(self.base, opts))
        self.assertTrue(stills.read_report(self.base, {**opts, "device": "cpu"}))

    def test_resume(self):
        self.command("check")
        self.assertFalse(self.root.exists())
        self.command("run", self.pause)
        self.assertIn("paused  16/64", self.command("status"))
        self.command("run")
        self.assertEqual(len(self.calls), 1)
        self.command("resume")
        self.assertEqual([x[0] for x in self.calls], ["blue-001", "blue-002", "gold-001"])
        cmd = self.calls[1][1]
        checkpoint = stills.render_dir(self.root, "blue-001") / "checkpoint.bin"
        self.assertEqual(cmd[cmd.index("--resume-from") + 1], str(checkpoint))
        self.assertEqual(checkpoint.read_bytes(), b"film")
        self.assertNotIn("--resume-from", self.calls[2][1])
        self.assertIn("done  128/128", self.command("run"))
        self.assertEqual(len(self.calls), 3)

    def test_missing_output_and_changed_inputs(self):
        self.command("run")
        (stills.render_dir(self.root, "gold-001") / "final.png").unlink()
        self.assertIn("gold  incomplete  ?/128", self.command("status"))
        with self.assertRaisesRegex(RuntimeError, "missing"):
            self.command("resume")
        (self.base / "pier.sgscene").write_bytes(b"new")
        with self.assertRaisesRegex(ValueError, "changed"):
            self.command("run")
        self.assertEqual(len(self.calls), 2)

    def test_track_inputs(self):
        pose = self.base / "framing.txt"
        pose.write_text("0 10 65 80 0 0 40")
        self.data["defaults"].update(track=pose.name, at=0)
        self.write()
        self.command("run")
        command = self.calls[0][1]
        self.assertEqual(command[command.index("--track") + 1], str(pose.resolve()))
        pose.write_text("0 10 65 80 0 0 30")
        with self.assertRaisesRegex(ValueError, "changed"):
            self.command("resume")

    def test_hard_interruption(self):
        def interrupted(cmd, **kwargs):
            self.pause(cmd, **kwargs)
            raise KeyboardInterrupt
        with self.assertRaises(KeyboardInterrupt):
            self.command("run", interrupted)
        self.assertIn("paused  16/64", self.command("status"))
        self.command("resume")
        self.assertIn("--resume-from", self.calls[1][1])

    def test_tracing_estimate(self):
        def eta(*events):
            text = "".join(f"[SpectralGI] render take: {e}\n" for e in events)
            return stills.remaining_time(stills.PROGRESS.findall(text), 1024)

        self.assertFalse(eta("1 samples, 1.00 s, tracing"))
        self.assertFalse(eta("resumed at 900 samples, 430 s", "901 samples, 432 s"))
        self.assertIn("1m 30s", eta("resumed at 624 samples, 500 s", "724 samples, 530 s, noise .2"))
        self.assertIn("8h 31m", eta("1 samples, 0.00 s, tracing", "2 samples, 30 s, noise .2"))
        self.assertFalse(eta("1020 samples, 325 s", "1024 samples, 355 s"))
        self.assertFalse(eta("60 samples, 500 s", "60 samples, 530 s"))

    def test_orphan(self):
        def finished(cmd, **kwargs):
            self.complete(cmd, **kwargs)
            raise KeyboardInterrupt

        with self.assertRaises(KeyboardInterrupt):
            self.command("run", finished)
        self.assertIn("done  64/64", self.command("status"))
        self.command("resume")
        self.assertEqual([x[0] for x in self.calls], ["blue-001", "gold-001"])

    def test_unpublished(self):
        def stop_before_publish(*args, **kwargs):
            raise KeyboardInterrupt

        with self.assertRaises(KeyboardInterrupt):
            self.command("run", stop_before_publish)
        self.assertIn("interrupted", self.command("status"))
        self.command("resume")
        self.assertEqual(self.calls[0][0], "blue-002")

    def test_guardrails(self):
        for edit in [{"name": "BLUE"}, {"name": "../bad"}, {"options": {"pause-file": "custom"}},
                     {"options": {"samples": 0}}, {"options": {"integrator": "mlt"}}]:
            self.data["shots"][1] = dict({"name": "gold", "scene": "pier.sgscene"}, **edit)
            self.write()
            with self.assertRaises(ValueError):
                self.command("check")
        self.assertFalse(self.calls)

    def test_layer_sizes(self):
        opts = {"samples": 8, "size": "128x72"}
        names = ("final.png", "beauty.exr", "albedo.exr", "normal.exr", "depth.exr", "beauty.sgstars")
        for f in names:
            (self.base / f).write_bytes(b"sample")
        info = "gpu_samples_per_pixel=8\nresolution=128x72\n"
        receipt = self.base / "render.txt"
        receipt.write_text(info + "".join(f"bytes.{f}=6\n" for f in names))
        self.assertIsNotNone(stills.read_report(self.base, opts))
        for name in names:
            (self.base / name).write_bytes(b"part")
            self.assertIsNone(stills.read_report(self.base, opts), name)
            (self.base / name).write_bytes(b"sample")
        receipt.write_text(info + "bytes.final.png=6\n")
        self.assertIsNone(stills.read_report(self.base, opts))
        receipt.write_text(info + "bytes.final.png=6\nbytes../outside.png=6\n")
        self.assertIsNone(stills.read_report(self.base, {**opts, "output": "png"}))

    def test_rgb_receipt(self):
        opts = {"samples": 8, "output": "exr", "color-exr": "on"}
        receipt = self.base / "render.txt"
        raw = "gpu_samples_per_pixel=8\n"
        for f in ("beauty.exr", "albedo.exr", "normal.exr"):
            (self.base / f).write_bytes(b"raw")
            raw += f"bytes.{f}=3\n"
        receipt.write_text(raw)
        self.assertIsNone(stills.read_report(self.base, opts))
        self.assertIsNotNone(stills.read_report(self.base, {"samples": 8, "output": "exr"}))
        receipt.write_text(raw + "color=color.exr\nbytes.color.exr=6\n")
        rgb = self.base / "color.exr"
        self.assertIsNone(stills.read_report(self.base, opts))
        rgb.write_bytes(b"rgb")
        self.assertIsNone(stills.read_report(self.base, opts))
        rgb.write_bytes(b"linear")
        self.assertIsNotNone(stills.read_report(self.base, opts))
        receipt.write_text(raw + "color=color.exr\n")
        self.assertIsNone(stills.read_report(self.base, opts))

    def test_retained_film(self):
        opts = {"samples": 8, "keep-film": "on", "output": "png"}
        (self.base / "final.png").write_bytes(b"sample")
        report = self.base / "render.txt"
        info = "gpu_samples_per_pixel=8\nbytes.final.png=6\n"
        film = self.base / "checkpoint.bin"
        report.write_text(info)
        self.assertIsNone(stills.read_report(self.base, opts))
        film.write_bytes(b"")
        self.assertIsNone(stills.read_report(self.base, opts))
        film.write_bytes(b"film")
        self.assertIsNotNone(stills.read_report(self.base, opts))
        report.write_text(info + "bytes.checkpoint.bin=4\n")
        self.assertIsNotNone(stills.read_report(self.base, opts))
        film.write_bytes(b"cut")
        self.assertIsNone(stills.read_report(self.base, opts))
        report.write_text(info + "bytes.unrelated.bin=3\n")
        (self.base / "unrelated.bin").write_bytes(b"cut")
        self.assertIsNone(stills.read_report(self.base, opts))

    def test_busy_state_reader(self):
        replace = stills.os.replace
        path = self.base / stills.REPORT
        path.write_text('{"old": true}')
        calls = []

        def busy(source, dest):
            self.assertTrue(json.loads(path.read_text())["old"])
            calls.append(dest)
            if len(calls) < 3:
                raise PermissionError("status is open")
            replace(source, dest)

        with patch.object(stills.os, "replace", side_effect=busy), patch.object(stills.time, "sleep"):
            stills.save(self.base, {"new": True})
        self.assertEqual(calls, [path]*3)
        self.assertEqual(json.loads(path.read_text()), {"new": True})
        with patch.object(stills.os, "replace", side_effect=PermissionError("denied")), \
                patch.object(stills.time, "sleep"), self.assertRaises(PermissionError):
            stills.save(self.base, {"other": True})
        self.assertEqual(json.loads(path.read_text()), {"new": True})

    def test_take_bytes(self):
        scene = self.base / "test.sgscene"
        scene.write_bytes(gzip.compress(struct.pack(">4siddfii", b"NSGS", 6, 0, 0, 1, 3840, 2160)))
        size = stills.take_bytes(scene, {})
        self.assertEqual(size, stills.take_bytes(scene, {"size": "3840X2160"}))
        self.assertGreaterEqual(size, 3840 * 2160 * (80 + 104 + 8))
        self.assertEqual(size, stills.take_bytes(scene, {"color-exr": "on"}))
        self.assertEqual(size - stills.take_bytes(scene, {"color-exr": "off"}), (12 * 3840 + 16) * 2160)
        with self.assertRaises(ValueError):
            stills.take_bytes(scene, {"output": "png", "color-exr": "on"})
        with self.assertRaises(ValueError):
            stills.take_bytes(scene, {"color-exr": "sometimes"})
        self.assertLess(size, 2 << 30)
        self.assertGreaterEqual(stills.take_bytes(scene, {"output": "png"}), 160 * 3840 * 2160)
        for invalid in [{"size": "16384x8192"}, {"size": "35000x1"}, {"output": "bundle"}]:
            with self.assertRaises(ValueError):
                stills.take_bytes(scene, invalid)
        scene.write_bytes(gzip.compress(b"NSGS"))
        with self.assertRaises(ValueError):
            stills.take_bytes(scene, {})

    def test_space_between_takes(self):
        self.data["reserveGiB"] = 35
        self.write()
        free = [types.SimpleNamespace(free=n) for n in (37 << 30, (35 << 30) + 1000)]
        with patch.object(stills.shutil, "disk_usage", side_effect=free):
            with self.assertRaisesRegex(RuntimeError, "gold.+35 GiB"):
                self.command("run")
        self.assertEqual([name for name, _ in self.calls], ["blue-001"])
        with patch.object(stills.shutil, "disk_usage", return_value=free[0]):
            self.command("resume")
        self.assertEqual([name for name, _ in self.calls], ["blue-001", "gold-001"])

    def test_background_streams(self):
        with patch.object(stills.subprocess, "Popen") as popen, contextlib.redirect_stdout(io.StringIO()):
            popen.return_value.wait.side_effect = stills.subprocess.TimeoutExpired("runner", 1)
            stills.launch(self.plan, "resume")
        cmd, = popen.call_args.args
        self.assertEqual(cmd[-2:], [str(self.plan), "resume"])
        self.assertNotIn("--background", cmd)
        opts = popen.call_args.kwargs
        self.assertTrue(opts["close_fds"])
        self.assertEqual(opts["stdin"], stills.subprocess.DEVNULL)
        self.assertEqual(opts["stderr"], stills.subprocess.STDOUT)
        self.assertEqual(Path(opts["stdout"].name).parent, self.base / "logs")
        self.assertTrue(opts["stdout"].closed)
        self.assertTrue(opts.get("creationflags") or opts.get("start_new_session"))

    def test_background_busy_report(self):
        with patch.object(stills.subprocess, "Popen") as popen, contextlib.redirect_stdout(io.StringIO()):
            popen.return_value.wait.return_value = 1
            with self.assertRaisesRegex(RuntimeError, "Runner exit 1"):
                stills.launch(self.plan, "run")

    def test_background_rejects_status(self):
        with patch.object(sys, "argv", ["stills.py", str(self.plan), "status", "--background"]), \
                contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
            stills.main()

    def test_sky_without_depth(self):
        options = {"samples": 12, "size": "128x72"}
        (self.base / "render.txt").write_text("gpu_samples_per_pixel=12\nresolution=128x72\n")
        for f in ("beauty.exr", "normal.exr", "final.png"):
            (self.base / f).write_bytes(b"film")
        self.assertIsNone(stills.read_report(self.base, options))
        (self.base / "albedo.exr").write_bytes(b"albedo")
        self.assertTrue(stills.read_report(self.base, options))
        self.assertIsNone(stills.read_report(self.base, {**options, "samples": 13}))
        self.assertIsNone(stills.read_report(self.base, {**options, "size": "128x73"}))
        with (self.base / "render.txt").open("a") as report:
            report.write("denoiser=OIDN\nprecipitation=layer\n")
        for name in ("weather.exr", "composite.exr", "denoised.exr"):
            self.assertIsNone(stills.read_report(self.base, options))
            (self.base / name).write_bytes(b"layer")
        self.assertTrue(stills.read_report(self.base, options))


if __name__ == "__main__":
    unittest.main()
