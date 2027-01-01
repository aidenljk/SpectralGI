"""Build and run the game-free renderer checks. See docs/testing.md."""
import argparse
import concurrent.futures as futures
import hashlib
import json
import os
import re
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import sgienv

ROOT = sgienv.REPO
TESTS = ROOT / "tests"

# Run each enabled Java case in a separate JVM. No OpenGL window, game
# installation or private capture is required for any of these groups.
JAVA = (("ObserverTest", "-DcpuOnly=true"), ("PigmentTest", "-DcpuOnly=true"),
        ("LeafOpticsTest", "-DcpuOnly=true"), ("SampleSequenceTest",),
        ("dev.spectralgi.api.WavelengthSamplerTest",),
        ("GraphicsProgramTest", "-Dparser=true"), ("dev.spectralgi.FogVolumeTest",), ("dev.spectralgi.SnowCoatingTest",), ("dev.spectralgi.LivePackTest",), ("WindTrackTest",), ("dev.spectralgi.WeatherTrackTest",), ("dev.spectralgi.ClimateWindowTest",), ("SceneFormatTest",), ("dev.spectralgi.LiveDisplayTest",),
        ("dev.spectralgi.FrameStreamTest", "-Xmx32m", "-XX:MaxDirectMemorySize=12m"),
        ("dev.spectralgi.CheckpointStreamTest", "-Xmx128m"), ("dev.spectralgi.OfflineDefaultsTest",), ("dev.spectralgi.JobArchiveTest",), ("dev.spectralgi.RecordingWriterTest",), ("dev.spectralgi.RecordingDeltasTest",), ("dev.spectralgi.CinemaLockTest",),
        ("dev.spectralgi.CameraTrackTest",), ("dev.spectralgi.FrameMotionTest",), ("dev.spectralgi.ShutterFilmTest",), ("dev.spectralgi.FilmScriptTest",),
        ("dev.spectralgi.ReferenceEnvironmentTest",), ("dev.spectralgi.FrameBudgetTest",), ("dev.spectralgi.ResolutionTest",),
        ("dev.spectralgi.FrameBlocksTest",), ("BubbleColumnsTest",), ("MineralLightTest",), ("LanternPrintTest",),
        ("FootprintTest",),
        ("TerrainCodecTest",), ("dev.spectralgi.ContactBoundaryTest",), ("dev.spectralgi.TorchCaptureTest",), ("dev.spectralgi.TorchFlameTest",),
        ("dev.spectralgi.TorchCaptureTest", "-Dspectralgi.torchFlame=false"),
        ("FilmFrameTest",), ("dev.spectralgi.FilmImageTest",), ("dev.spectralgi.FilmStatisticsTest",),
        ("dev.spectralgi.StarGuideTest",), ("dev.spectralgi.BoatTrailTest",), ("dev.spectralgi.WaterPatchTest",),
         ("dev.spectralgi.EntityAtlasTest",), ("dev.spectralgi.NativeCacheTest",), ("dev.spectralgi.FocusTrackTest",), ("dev.spectralgi.SectionSweepTest",), ("dev.spectralgi.HorizonTileTest",),
        ("dev.spectralgi.DistantMeshTest",), ("dev.spectralgi.LandscapeExtentTest",),
        ("dev.spectralgi.TerrainEdgeTest",), ("dev.spectralgi.RegionChunkReaderTest",),
        ("MaterialMapTest",), ("MaterialGraphTest", "-Xmx32m"), ("dev.spectralgi.MaterialIndexTest", "-Xmx32m"),
        ("dev.spectralgi.MaterialTilesTest", "-Xmx32m"), ("dev.spectralgi.PanelPackingTest",),
        ("dev.spectralgi.LinearRgbTest", "-Xmx16m"), ("dev.spectralgi.DetailLayoutTest",), ("AngularDiscTest",),
        ("dev.spectralgi.DetailFilterTest","-Xmx32m"),
        ("dev.spectralgi.ModelPaletteTest",), ("dev.spectralgi.ModelMeshTest",),
        ("PackExamplesTest",), ("PackFileTest",), ("dev.spectralgi.PostChainTest",))
GPU = (("OpticsCheck",), ("ExposureTest",), ("NativeBoundaryTest",), ("NativeLifetimeTest",), ("dev.spectralgi.LiveMaterialTest",), ("dev.spectralgi.FilmSpaceTest",),
       ("dev.spectralgi.WaterPathTest",), ("dev.spectralgi.LandscapeUploadTest",),
       ("dev.spectralgi.FilmImageTest", "-Ddevelop=true"),
       ("dev.spectralgi.EntityAtlasTest", "-Dgpu=true"), ("GeometryLifetimeTest",),
       ("GraphicsProgramTest",), ("dev.spectralgi.FogVolumeTest", "-Dnative=true"), ("dev.spectralgi.SnowCoatingTest", "-Dnative=true"), ("ObserverTest",), ("PigmentTest",), ("LeafOpticsTest",), ("HeightFogTest",), ("TerminalSegmentTest",),
       ("dev.spectralgi.ShutterRenderTest",), ("dev.spectralgi.ShutterRenderTest", "-Dcpu=true"),
       ("dev.spectralgi.CinemaIntegratorTest",), ("dev.spectralgi.RecordingReplayTest",), ("dev.spectralgi.LiveTimingTest",),
       ("dev.spectralgi.GuideHistoryTest",), ("dev.spectralgi.AdaptiveLifecycleTest",),
       ("dev.spectralgi.AdaptiveMovieTest",), ("dev.spectralgi.AdaptiveStartupTest",),
       ("dev.spectralgi.ReconSupportTest",), ("dev.spectralgi.ReconBoundaryTest",),
       ("dev.spectralgi.ReconForegroundTest", "-Dcloud=true"),
       ("dev.spectralgi.CameraGlintTest",), ("dev.spectralgi.DirectDiskTest",),
       ("dev.spectralgi.WaterImageTest",), ("dev.spectralgi.PoolBoundaryTest",),
       ("dev.spectralgi.CinemaIntegratorTest", "-Dspectralgi.cinemaRr=1"),
       ("RayQueryTest",), ("VertexNormalsTest",), ("PanelQueryTest",),
       ("dev.spectralgi.PanelOpacityTest",), ("dev.spectralgi.TextureResidencyTest",),
       ("dev.spectralgi.LiveDetailTest",),
       ("dev.spectralgi.LunarPrintTest",),
       ("PaneSeamTest",), ("ManifoldParity",),
       ("ManifoldParity", "-Dcpu=true", "-Ddisp=true", "-Dlevel=319.9",
        "-Dwidth=48", "-Dheight=30", "-Druns=6", "-Dsamples=96"),
       ("ReflectedSunTest",), ("TankSunTest",), ("PoolWallTest",), ("ShoreSunTest",),
       ("InternalSunTest",), ("WindowSunTest",), ("WindowGhostTest",), ("LensTest",), ("CriticalInterfaceTest",),
       ("SubsurfaceTest",), ("SlabTest",), ("MeasuredMetalTest",), ("BrushedMetalTest",), ("SheenTest",), ("RoughGlassTest",), ("PaneRainTest",), ("RainFilmTest",), ("RoughDiffuseTest",),
       ("BoundaryBudgetTest",), ("SpectralFilmTest",), ("EmissionMapTest",), ("WetSurfaceTest",), ("SnowSurfaceTest",), ("SnowQueryTest",),
       ("SpectralProposalTest",), ("SpectralPackTest",), ("AtmosphereTest",), ("SkyTransportTest",),
       ("SolarSpectrumTest",), ("SkySamplingTest",), ("SkyDeviceTest",), ("AerialTest",), ("AirglowTest",), ("StellarTest",), ("LunarTest",), ("MoonAirTest",),
       ("CloudChartTest",), ("CloudShadowTest",), ("CloudSegmentTest",), ("CloudSpectrumTest",), ("SkyPatchTest",),
       ("SkylineTest",), ("FarBloomTest",),
       ("dev.spectralgi.TerrainEdgeGpuTest",),
       ("PrecipitationTest",), ("StrokeAirTest",), ("WaterGeometryTest",), ("WaterGeometryTest", "-Dspectrum=true"), ("WaterGeometryTest", "-Dhull=true"),
       ("WaterLampTest",), ("WaterRouletteTest",), ("WindowPoolTest",), ("SunlitBedTest",), ("WaterExitTest",), ("SolarMeshTest",), ("FoldedSunTest",), ("WaterPhaseTest",), ("BubbleTest",), ("BubbleLightingTest",), ("BubbleLiveTest",), ("WhitecapTest",), ("WaterTintTest",), ("WaterFieldTest", "-Dsun=true"),
       ("WaterFieldTest", "-Dwhitecaps=true"), ("GrazingWaterTest",), ("GlitterTest",),
       ("LiveSpectrumTest",), ("LiveFogTest",), ("MistMirrorTest",), ("LiveSamplingTest",), ("LiveCompileTest",), ("StartQueueTest",), ("TransmissionTest",), ("PrismEnergyTest",),
       ("SolidSunTest",), ("FilmResponseTest",), ("ManyLightsTest",), ("LightGridUpdateTest",), ("SpriteLampTest",), ("LampFootprintTest",),
       ("ReferenceDeltaTest",), ("dev.spectralgi.OpenWaterTest",),
       ("LocalLightingTest",), ("EquiangularTest",),
       ("ImmersionTest",), ("LightningTest",), ("RainLightingTest",), ("RainbowTest",))
DLSS = (("DomeResolveTest",), ("PostPixelsTest",), ("RrIsolationTest",), ("OpticalMeterTest",), ("RidgeMeterTest",),
        ("dev.spectralgi.WaterPathTest", "-Drr=true"),
        ("LampFootprintTest", "-DlampOutput=true"))
CAPTURE = (("CameraGuidesTest",), ("CameraGuidesTest", "-Dlens=true"),
           ("HeadlessFilmTest",), ("HeadlessFilmTest", "-Dlens=true"), ("HeadlessFilmTest", "-Ddevice=cpu"),
           ("dev.spectralgi.FilmWalkTest", "-Dwater=true"),
           ("dev.spectralgi.FilmWalkTest", "-Dwater=true", "-Dsensor=true", "-Dlens=true", "-Dbranched=true"),
           ("CheckpointDevicesTest",))
EXTENDED = {"BubbleLightingTest", "WaterTintTest", "LensTest", "GraphicsProgramTest", "CriticalInterfaceTest", "SubsurfaceTest", "BrushedMetalTest", "RoughGlassTest", "RoughDiffuseTest",
            "SpectralFilmTest", "SpectralProposalTest", "SpectralPackTest", "CloudShadowTest",
            "CloudSegmentTest", "ManyLightsTest", "LightningTest", "ImmersionTest", "RainbowTest", "AerialTest", "AirglowTest", "LunarTest"}


def test_inputs(name, scenes):
    if name == "PigmentTest":
        return [ROOT / "examples/packs/three-band.sgi"]
    if name in ("PackExamplesTest", "PackFileTest", "SpectralPackTest"):
        return [ROOT / "examples/packs"]
    if name == "CameraGuidesTest":
        return scenes
    if name in ("HeadlessFilmTest", "CheckpointDevicesTest", "dev.spectralgi.FilmWalkTest"):
        return scenes[:1]
    return []


def run(log, cmd, env=None, append=False):
    with log.open("ab" if append else "wb") as out:
        out.write((subprocess.list2cmdline(list(map(str, cmd))) + "\n").encode("utf-8"))
        out.flush()
        try:
            result = subprocess.run(cmd, cwd=log.parent, env=env, stdout=out,
                                    stderr=subprocess.STDOUT, check=False)
            return result.returncode == 0
        except OSError as exc:
            out.write((str(exc) + "\n").encode("utf-8"))
            return False


def unpack_bridge(jar, log):
    # Only run on a trusted build. Ignore all other members and paths.
    name = "native/windows-x86_64/ngxbridge.dll"
    target = log.parent / "ngxbridge.dll"
    with zipfile.ZipFile(jar) as archive:
        if archive.namelist().count(name) != 1:
            raise ValueError(f"expected exactly one {name}")
        data = archive.read(name)
    target.write_bytes(data)
    with log.open("a", encoding="utf-8") as out:
        print(name, hashlib.sha256(data).hexdigest(), file=out)
    return target


def native_case(src, base, compiler, bridge_jar=None):
    directory = base / src.stem
    directory.mkdir()
    log = directory / "test.log"
    exe = directory / ("test.exe" if os.name == "nt" else "test")
    args = [compiler, "-O2", "-std=c++17", "-UNDEBUG"]
    if os.name == "nt":
        args.extend(["-DNOMINMAX", "-D_WIN32_WINNT=0x0A00", "-static"])
    if bridge_jar:
        args.extend(["-municode", "-Wall", "-Wextra", "-Werror"])
    env = dict(os.environ)
    if os.path.dirname(compiler):
        env["PATH"] = str(Path(compiler).resolve().parent) + os.pathsep + env["PATH"]
    start = time.perf_counter()
    ok = run(log, [*args, src, "-o", exe], env)
    if ok:
        try:
            inputs = [unpack_bridge(bridge_jar, log)] if bridge_jar else []
            ok = run(log, [exe, *inputs], env, append=True)
        except (OSError, ValueError, RuntimeError, zipfile.BadZipFile) as exc:
            with log.open("a", encoding="utf-8") as out:
                print(f"Cannot read packaged bridge: {exc}", file=out)
            ok = False
    return log, ok, time.perf_counter() - start


def java_case(args, base, java, cp, sequence, inputs):
    name, *opts = args
    directory = base / f"{sequence:02}-{name}"
    directory.mkdir()
    log = directory / "test.log"
    # The sampler probe inspects the raw real-time samples instead of a
    # temporally filtered image. Do not leak the flag into other JVMs.
    env = dict(os.environ)
    # Keep outputs isolated while using one verified DLL set per report.
    env.setdefault("SPECTRALGI_NATIVE_CACHE", str(base / "native-cache"))
    env.pop("SPECTRALGI_READ_SAMPLE", None)
    if name in ("dev.spectralgi.TextureResidencyTest", "dev.spectralgi.PanelOpacityTest"):
        env.setdefault("SPECTRALGI_TEXTURE_STREAM", "2")
        env["SPECTRALGI_MATERIAL_LOG"] = "1"
    if name == "dev.spectralgi.ReconForegroundTest":
        env.update(SPECTRALGI_RECONNECT="1", SPECTRALGI_RECON_PILOT="0")
    if name == "dev.spectralgi.WaterImageTest":
        # Force both strict adaptive estimators through the water-disc path.
        env.update(SPECTRALGI_ADAPT_IMAGES="11", SPECTRALGI_ADAPT_KFORCE="1",
                   SPECTRALGI_RECONNECT="0", SPECTRALGI_SOLAR_MIS="1",
                   SPECTRALGI_WATER_GUIDE="11")
    if name == "dev.spectralgi.AdaptiveLifecycleTest":
        env["SPECTRALGI_ADAPT_KFORCE"] = "3"
        env["SPECTRALGI_ADAPTIVE_TILES"] = str(directory.resolve() / "tiles.txt")
    if name in ("BubbleLiveTest", "WaterLampTest", "WaterRouletteTest", "WindowPoolTest", "SunlitBedTest", "WaterExitTest", "GlitterTest", "ManyLightsTest", "LiveSamplingTest") or (
            name == "LampFootprintTest" and "-DlampOutput=true" not in opts):
        env["SPECTRALGI_READ_SAMPLE"] = "1"
    start = time.perf_counter()
    command = [java, "--enable-native-access=ALL-UNNAMED", "-cp", cp, *opts, name, *inputs]
    if name == "TransmissionTest":
        # Identical seeds, two shader banks, then no, limited and full capacity.
        # Verify actual coverage. A comparison against another inline run would
        # tell us nothing about the continuation or the overflow path.
        tape = directory / "control.f32"
        env.update(SPECTRALGI_READ_SAMPLE="1", SPECTRALGI_TRANSMISSION_LOG="1",
                   SPECTRALGI_TRANSMISSION_SYNC="1", SPECTRALGI_CAMERA_SPLIT="2")
        for mib in (0, 1, 384):
            env["SPECTRALGI_TRANSMISSION_MIB"] = str(mib)
            env["SPECTRALGI_SER"] = "1" if mib else "0"
            log = directory / f"{mib}MiB.log"
            ok = run(log, [*command, str(tape)], env)
            lines = log.read_text(encoding="utf-8", errors="replace")
            events = [(int(i), int(a), int(b)) for i, a, b in re.findall(
                r"transmission frame (\d+) demand (\d+) capacity (\d+)", lines)]
            # Seven draws per scene. Count each separately so a silent
            # fallback in the custom bank or the water test cannot pass.
            for first_frame in (0, 7, 14, 21):
                scene = [(a, b) for i, a, b in events if first_frame <= i < first_frame + 7]
                if mib == 1:
                    ok &= any(a > b > 0 for a, b in scene)
                elif mib:
                    ok &= any(b >= a > 0 for a, b in scene)
                else:
                    ok &= bool(scene) and all(b == 0 for _, b in scene)
            if not ok or not any(line.startswith("PASS") for line in lines.splitlines()):
                return log, False, time.perf_counter() - start
        tape.unlink()
        return log, True, time.perf_counter() - start
    if name in ("SolarMeshTest", "FoldedSunTest"):
        mesh = name == "SolarMeshTest"
        # The proposal switch is cached on first use. Start with the same RNG and
        # sample counter in two processes and include a zero-displacement control.
        command.append(str(directory / ("mean-plane.f32" if mesh else "fold-stats.f64")))
        env["SPECTRALGI_WATER_GUIDE"] = "2" if mesh else "5"
        if mesh:
            env["SPECTRALGI_READ_SAMPLE"] = "1"
        control = directory / "control.log"
        if not run(control, command, env):
            return control, False, time.perf_counter() - start
        env["SPECTRALGI_WATER_GUIDE"] = "5" if mesh else "7"
    ok = run(log, command, env)
    if ok:
        lines = log.read_text(encoding="utf-8", errors="replace").splitlines()[1:]
        ok = any(line.strip().startswith("PASS") for line in lines)
    return log, ok, time.perf_counter() - start


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("suite", choices=("native", "java", "gpu", "all", "bridge"))
    parser.add_argument("--jar", type=Path, default=sgienv.JAR)
    parser.add_argument("--output", type=Path, help="new report directory")
    parser.add_argument("--jobs", type=int, default=2, help="concurrent native builds")
    parser.add_argument("--scene", action="append", type=Path, default=[],
                        help="guide parity on each capture, checkpoint and EXR tests on the first")
    parser.add_argument("--dlss", action="store_true", help="also require DLSS Ray Reconstruction")
    parser.add_argument("--all-modes", action="store_true",
                        help="exercise all available estimators in supported tests (long GPU run)")
    parser.add_argument("--only", action="append", default=[], help="case name, repeatable")
    args = parser.parse_args()
    args.jar = args.jar.resolve()
    if args.jobs < 1:
        parser.error("--jobs must be positive")
    if (args.scene or args.dlss or args.all_modes) and args.suite not in ("all", "gpu"):
        parser.error("--scene, --dlss and --all-modes require gpu or all")
    scenes = [path.resolve() for path in args.scene]
    if any(not file.is_file() for file in args.scene):
        parser.error("missing capture")
    cpp, jvm = [], []
    if args.suite in ("native", "all"):
        # The bridge check loads a DLL from a trusted Windows build only.
        cpp = [f for f in sorted((TESTS / "native").glob("*.cpp")) if f.stem != "ngxprobe"]
    bridge_jar = None
    if args.suite == "bridge":
        if os.name != "nt":
            parser.error("bridge requires Windows x64")
        bridge_jar = args.jar
        cpp = [TESTS / "native/ngxprobe.cpp"]
    if args.suite in ("java", "all"):
        jvm.extend(JAVA)
    if args.suite in ("gpu", "all"):
        for case in GPU:
            jvm.append((*case, "-Dall=true") if args.all_modes and case[0] in EXTENDED else case)
        if args.all_modes:
            jvm.extend((("ModuleSwitchTest",), ("FilmEdgeTest",), ("PhotonStorageTest",)))
        if args.dlss:
            jvm.extend(DLSS)
        if scenes:
            jvm.extend(CAPTURE)
    if args.only:
        unknown = set(args.only) - {f.stem for f in cpp} - {t[0] for t in jvm}
        if unknown:
            parser.error(f"unavailable test(s) in this suite: {sorted(unknown)}")
        cpp = [f for f in cpp if f.stem in args.only]
        jvm = [t for t in jvm if t[0] in args.only]
    if (jvm or bridge_jar) and not args.jar.is_file():
        parser.error("build the mod jar first or use --jar")
    if args.output:
        base = args.output.resolve()
        base.mkdir(parents=True, exist_ok=False)
    else:
        base = Path(tempfile.mkdtemp(prefix="spectralgi-tests-"))
    print(f"Report directory {base}", flush=True)
    results = []
    report = {"suite": args.suite, "all_modes": args.all_modes, "dlss": args.dlss,
              "scenes": list(map(str, scenes)), "tests": results}
    if jvm or bridge_jar:
        report.update(jar=str(args.jar), sha256=hashlib.sha256(args.jar.read_bytes()).hexdigest())

    def record(item):
        log, ok, elapsed = item
        label = log.parent.name
        results.append(dict(case=label, passed=ok, seconds=round(elapsed, 4),
                            log=str(log.relative_to(base))))
        (base / "report.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        print(f"{'PASS' if ok else 'FAIL'} {label} {elapsed:.2f}s", flush=True)

    if cpp:
        compiler = sgienv.setting("gxx") or shutil.which("g++") or "g++"
        with futures.ThreadPoolExecutor(args.jobs) as pool:
            tasks = [pool.submit(native_case, f, base, compiler, bridge_jar) for f in cpp]
            for task in futures.as_completed(tasks):
                record(task.result())
    if jvm:
        jdk = sgienv.jdk()
        java, javac = [str(jdk / "bin" / cmd) if jdk else cmd for cmd in ("java", "javac")]
        out = base / "classes"
        out.mkdir()
        files = sorted(TESTS.glob("*.java")) + sorted((TESTS / "terrain").glob("*.java"))
        files.append(ROOT / "tools/OpticsCheck.java")
        selected = {case[0] for case in jvm}
        for folder, name in (("bubble-columns", "BubbleColumns"), ("mineral-light", "MineralLight"),
                             ("ginkgo", "LanternPrint")):
            if name + "Test" in selected:
                files.extend([TESTS / "examples" / (name + "Test.java"),
                              ROOT / "examples" / folder / (name + ".java")])
        log = out / "test.log"
        start = time.perf_counter()
        built = run(log, [javac, "--release", "21", "-encoding", "UTF-8",
                          "-proc:none", "-cp", args.jar, "-d", out, *files])
        record((log, built, time.perf_counter() - start))
        if built:
            cp = os.pathsep.join((str(args.jar), str(out)))
            for i, case in enumerate(jvm):
                record(java_case(case, base, java, cp, i, test_inputs(case[0], scenes)))
    failed = [r["case"] for r in results if not r["passed"]]
    print(f"{len(results)-len(failed)}/{len(results)} checks passed")
    if failed:
        print("See test.log for", ", ".join(failed))
    return int(bool(failed) or not results)


if __name__ == "__main__":
    sys.exit(main())
