"""Build both example mods, the gallery and an optional blue glaze study."""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
# Focus in blocks, then f-number. Match the camera in Studio.java.
LENSES = {"tea": ("3.1", "1.25"), "pond": ("8.3", "7.1")}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path, help="a fresh directory")
    parser.add_argument("--jar", type=Path, help="SpectralGI mod jar")
    parser.add_argument("--jdk", type=Path, help="root of JDK 21 or newer (default PATH)")
    parser.add_argument("--pack-size", type=int, default=128, choices=[32, 64, 128, 256, 512, 1024])
    parser.add_argument("--flat", action="store_true", help="also generate faceted comparison scenes")
    parser.add_argument("--glaze", nargs=2, type=float, metavar=("ROUGHNESS", "RELIEF"),
                        help="Also bake a blue bowl and a standalone resource pack")
    parser.add_argument("--render", choices=["tea", "pond", "both", "glaze"],
                        help="Render a study, or choose both for the tea table and pond")
    parser.add_argument("--size", default="1280x720")
    parser.add_argument("--samples", type=int, default=64)
    args = parser.parse_args()
    if args.samples < 1:
        parser.error("--samples must be positive")
    if args.render == "glaze" and args.glaze is None:
        args.glaze = (.12, .024)
    if args.glaze is not None:
        roughness, relief = args.glaze
        if not (.08 <= roughness <= .65 and 0 <= relief <= .08):
            parser.error("Expected roughness in [0.08, 0.65] and relief in [0, 0.08]")
    mod = args.jar
    if mod is None:
        jars = [j for d in ("mod", "build/libs") for j in (ROOT / d).glob("spectralgi-*.jar")
                if not j.name.endswith(("-sources.jar", "-javadoc.jar"))]
        if len(jars) != 1:
            parser.error("Select a mod jar with --jar")
        mod = jars[0]
    if not mod.is_file():
        parser.error(f"Missing jar {mod}")
    mod = mod.resolve()

    def binary(name):
        exe = shutil.which(name, path=str(args.jdk / "bin") if args.jdk else None)
        if not exe:
            parser.error(f"Missing {name}. Set --jdk to a JDK 21 or newer")
        return str(Path(exe).resolve())

    javac, java = map(binary, ("javac", "java"))
    out = args.output.resolve()
    if out.exists():
        parser.error(f"Output already exists. Choose a new folder for this study ({out})")
    out.mkdir(parents=True)

    def run(*cmd):
        subprocess.run(cmd, cwd=out, check=True)

    def compile_java(src, classes, cp, *extra):
        classes.mkdir()
        run(javac, "-proc:none", "--release", "21", "-encoding", "UTF-8",
            "-d", classes, "-cp", cp, src, *extra)

    run(sys.executable, "-B", HERE / "garden.py", out, "--size", str(args.pack_size))
    with tempfile.TemporaryDirectory(dir=out) as tmp:
        libs = [mod]
        for project, main_class in (("celadon", "Celadon"), ("lantern-pool", "LanternPool")):
            src = HERE.parent / project
            classes = Path(tmp) / project
            # Compile the two extensions separately. Neither needs the other.
            compile_java(src / (main_class + ".java"), classes, mod)
            target = out / (project + ".jar")
            with zipfile.ZipFile(target, "x") as jar:
                for file in [src / "fabric.mod.json", *sorted(classes.rglob("*.class"))]:
                    name = file.name if file.parent == src else file.relative_to(classes).as_posix()
                    jar.writestr(zipfile.ZipInfo(name), file.read_bytes(), compress_type=zipfile.ZIP_DEFLATED)
            libs.append(target)
        studio = Path(tmp) / "studio"
        extras = [HERE / "GlazeStudy.java"] if args.glaze else []
        compile_java(HERE / "Studio.java", studio, os.pathsep.join(map(str, libs)), *extras)
        cp = os.pathsep.join(map(str, [*libs, studio]))
        for style in (["smooth", "flat"] if args.flat else ["smooth"]):
            run(java, "-cp", cp, "-Dkiln.flat=" + str(style == "flat").lower(),
                "Studio", "Kiln.zip", style)
        if args.glaze:
            run(java, "-cp", cp, "GlazeStudy", "Kiln.zip", "glaze", *map(str, args.glaze))
    # The scene already contains the materials, normals and environment.
    # Only SpectralGI is on the rendering class path.
    if args.render:
        jobs = {name: (out / "smooth" / (name + ".sgscene"), lens)
                for name, lens in LENSES.items() if args.render in ("both", name)}
        if args.render == "glaze":
            jobs["glaze"] = (out / "glaze" / "bowl.sgscene", (".94", "5.6"))
        for scene, (source, (focus, f_stop)) in jobs.items():
            run(java, "--enable-native-access=ALL-UNNAMED", "-cp", mod,
                "dev.spectralgi.Headless", "photo", source,
                scene, "--size", args.size, "--samples", str(args.samples), "--integrator", "path",
                "--denoiser", "oidn", "--look", "on", "--exposure", "captured",
                "--focus", focus, "--f-stop", f_stop, "--sensor-width", "36")
    print(out)


if __name__ == "__main__":
    main()
