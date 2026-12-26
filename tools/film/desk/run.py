"""Build or launch the optional SpectralGI film viewer with a local JDK 21+."""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[1]))
import sgienv


def tool(name):
    jdk = sgienv.jdk()
    binary = shutil.which(name, path=str(jdk / "bin") if jdk else None)
    if not binary:
        raise RuntimeError(f"Missing {name}. Select a JDK 21 or newer with SPECTRALGI_JDK.")
    return binary


def bundle(classes, target):
    paths = sorted(classes.rglob("*.class"))
    if not any(p.name == "FilmDesk.class" for p in paths):
        raise RuntimeError("FilmDesk.class is missing")
    target.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(target, "x") as jar:
        for p in paths:
            name = p.relative_to(classes).as_posix()
            if not name.startswith("dev/spectralgi/desk/"):
                raise RuntimeError(f"Unexpected class {name}")
            entry = zipfile.ZipInfo(name)
            entry.external_attr = 0o100644 << 16
            jar.writestr(entry, p.read_bytes(), compress_type=zipfile.ZIP_DEFLATED, compresslevel=6)
    print(f"{len(paths)} classes in {target}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("take", type=Path, nargs="?", help="render folder, render.txt, final.png or RGB EXR")
    parser.add_argument("--jar", type=Path, default=sgienv.JAR, help="built renderer JAR")
    parser.add_argument("--library", type=Path, action="append", default=[], help="one renders directory")
    parser.add_argument("--copies", type=Path, help="proposed directory for new PNGs")
    parser.add_argument("--lang", choices=("en", "zh"))
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--test", action="store_true", help="run UI checks offscreen against a full film")
    mode.add_argument("--package", type=Path, help="write a new viewer JAR without renderer binaries")
    parser.add_argument("--screens", type=Path, help="save UI proofs during --test")
    args = parser.parse_args()
    if not args.jar.is_file():
        parser.error("Build SpectralGI first or supply --jar")
    if args.test and not args.take:
        parser.error("--test requires a render folder")
    if args.screens and not args.test:
        parser.error("--screens requires --test")
    jar = args.jar.resolve()
    with tempfile.TemporaryDirectory(prefix="sgi-film-desk-") as folder:
        sources = sorted(HERE.glob("*.java"))
        subprocess.run([tool("javac"), "-proc:none", "--release", "21", "-Xlint:all", "-Werror",
                        "-encoding", "UTF-8", "-cp", jar, "-d", folder, *sources], check=True)
        if args.package:
            bundle(Path(folder), args.package)
            return
        cmd = [tool("java"), "-Xmx3g", "-XX:ActiveProcessorCount=4", "--enable-native-access=ALL-UNNAMED",
               "-Dsun.java2d.d3d=false", "-Dsun.java2d.opengl=false"]
        if args.lang:
            cmd.append("-Dspectralgi.desk.lang=" + args.lang)
        if args.test:
            cmd.append("-Djava.awt.headless=true")
        cmd += ["-cp", os.pathsep.join([folder, str(jar)]), "dev.spectralgi.desk.FilmDesk" + ("Test" if args.test else "")]
        if args.take:
            cmd.append(args.take)
        if args.test:
            if args.screens:
                cmd.append(args.screens)
        else:
            for location in args.library:
                cmd += ["--library", location]
            if args.copies:
                cmd += ["--copies", args.copies]
        subprocess.run(cmd, check=True)


if __name__ == "__main__":
    main()
