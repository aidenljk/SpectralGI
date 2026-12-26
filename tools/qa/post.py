"""Exercise production shader packs in a hidden GLFW window and optionally a cold Minecraft queue."""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import sgienv
from instance.install_jar import install


def title_queue(args):
    """Start a fresh local profile with no saves. Inputs remain outside the profile."""
    game = args.output.resolve()
    take = args.recording.resolve()
    game.mkdir(parents=True, exist_ok=False)
    install(args.jar, game)
    if args.sodium:
        shutil.copyfile(args.sodium, game / "mods/sodium.jar")
    (game / "options.txt").write_text("onboardAccessibility:false\nfullscreen:false\n", encoding="utf-8")
    for name in ("SGI-Test-Weather", "SGI-Test-Core"):
        shutil.copytree(sgienv.REPO / "tests/shaderpacks" / name, game / "shaderpacks" / name)
    queue = game / "spectralgi/queue"
    queue.mkdir(parents=True)
    jobs = [("named", "SGI-Test-Weather"), ("disabled", ""), ("absent", "missing.zip"), ("movie", "*")]
    for order, (job, shader) in enumerate(jobs):
        movie = job == "movie"
        source = take if movie else take / "base.sgscene"
        props = dict(type="cinema" if movie else "photo", scene=source.as_posix(), order=order,
                     shaderPack=shader, width=384, height=216, fps=24, integrator="PATH",
                     devices="GPU", samples=2, denoiser="NONE", look="false", png="true", exr="false")
        (queue / f"{job}.job").write_text("".join(f"{k}={v}\n" for k, v in props.items()), encoding="utf-8")

    command = (r"& .\tools\instance\Launch.ps1 -Menu -GameDirectory $env:SGI_TEST_GAME -Width 800 -Height 480 "
               "-JvmOption @('-Dspectralgi.qaTitleQueue=true','-Dspectralgi.cinemaEnd=3',"
               "'-Dspectralgi.shaderPackOn=true','-Dspectralgi.shaderPack=SGI-Test-Core'); exit $LASTEXITCODE")
    with (game / "title.log").open("wb") as log:
        subprocess.run(["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", command],
                       cwd=sgienv.REPO, env={**os.environ, "SGI_TEST_GAME": str(game)}, check=True,
                       stdout=log, stderr=subprocess.STDOUT)
    for job, shader in jobs:
        out = game / "spectralgi/renders" / job
        if "status=done" not in (queue / f"{job}.job").read_text(encoding="utf-8").splitlines():
            raise RuntimeError(f"Unfinished {job} in {game}. See title.log")
        report = (out / "render.txt").read_text(encoding="utf-8").splitlines()
        names = sorted(p.stem for p in out.glob("*.png") if not p.stem.endswith("-post"))
        if job == "movie":
            entries = [line.split() for line in (out / "frames.index").read_text().splitlines()
                       if line.startswith("frame-")]
            if sorted(row[0] for row in entries) != names or any(int(row[1]) != 130 for row in entries):
                raise RuntimeError(f"Post receipts do not match {names}")
            label = "SGI-Test-Core (frame-NNNNN-post.png)"
        else:
            label = shader + " (final-post.png)" if job == "named" else "none"
        if not names or "png_shader_pack=" + label not in report:
            raise RuntimeError(f"Missing {label} or missing frames in {out}")
        for stem in names:
            post = out / (stem + "-post.png")
            if post.exists() != (label != "none"):
                raise RuntimeError(f"Unexpected post file selection in {out}")
            if post.exists():
                data = post.read_bytes()
                if not data.startswith(b"\x89PNG\r\n\x1a\n") or data == (out / (stem + ".png")).read_bytes():
                    raise RuntimeError(f"Invalid or unchanged {post}")
        print("PASS", job, len(names), label)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=sgienv.JAR)
    parser.add_argument("--modern", action="store_true", help="also exercise the OpenGL 4.6 indexed blend path")
    parser.add_argument("--recording", type=Path, help="also run a Windows title-screen queue on this recording")
    parser.add_argument("--output", type=Path, help="new game directory for --recording")
    parser.add_argument("--sodium", type=Path, help="optional Sodium jar for the title-screen check")
    args = parser.parse_args()
    if args.recording:
        if not args.output or args.output.exists() or not (args.recording / "base.sgscene").is_file():
            parser.error("--recording needs a captured take and --output pointing to a new directory")
        if os.name != "nt" or (args.sodium and not args.sodium.is_file()):
            parser.error("The optional title queue uses the Windows development launcher and a local jar for --sodium")
    elif args.output or args.sodium:
        parser.error("--output and --sodium require --recording")
    jdk = sgienv.jdk()
    libraries = sgienv.instance() / "runtime/libraries"
    client = sgienv.deps() / "java/mc-inter.jar"
    if not (args.jar.is_file() and libraries.is_dir() and client.is_file()):
        parser.error("Run tools/build.py first. The GL test uses the development game libraries.")
    classpath = [args.jar.resolve(), client]
    classpath.extend(p for p in sorted(libraries.rglob("*.jar")) if not p.name.startswith("intermediary-"))
    tests = sgienv.REPO / "tests"
    with tempfile.TemporaryDirectory(prefix="sgi-gl-") as path:
        root = Path(path)
        cp = os.pathsep.join(str(p) for p in [root, *classpath])

        def via_file(tool, argv):
            exe = jdk / "bin" / tool if jdk else shutil.which(tool)
            params = root / "args.txt"
            params.write_text("".join('"' + str(a).replace(chr(92), "/") + '"\n' for a in argv), encoding="utf-8")
            subprocess.run([str(exe), "@" + str(params)], cwd=root, check=True)

        via_file("javac", ["-proc:none", "--release", "21", "-encoding", "UTF-8", "-cp", cp,
                           "-d", root, tests / "gl/ShaderStateTest.java"])
        for profile in (["base", "modern"] if args.modern else ["base"]):
            via_file("java", ["--enable-native-access=ALL-UNNAMED", "-cp", cp,
                              "dev.spectralgi.ShaderStateTest", tests / "shaderpacks", profile])
    if args.recording:
        title_queue(args)


if __name__ == "__main__":
    main()
