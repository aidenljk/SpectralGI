"""Build or run the CPU material lab. Windows x64, MinGW-w64, JDK 21+, built renderer jar."""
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

CLIENT = "material-lab.jar"
LIBRARY = "material-cpu.dll"


def tool(name):
    jdk = sgienv.jdk()
    path = shutil.which(name, path=str(jdk / "bin") if jdk else None)
    if not path:
        raise RuntimeError(f"Missing {name}. Set SPECTRALGI_JDK or jdk in local.properties.")
    return Path(path).resolve()


def build(output, jar, classes):
    jdk = tool("javac").parent.parent
    include = jdk / "include"
    compiler = sgienv.setting("gxx") or shutil.which("g++")
    if not compiler or not (include / "win32/jni_md.h").is_file():
        raise RuntimeError("Need MinGW-w64 and Windows JDK headers")
    env = os.environ.copy()
    if os.path.dirname(compiler):
        env["PATH"] = str(Path(compiler).resolve().parent) + os.pathsep + env["PATH"]
    subprocess.run([tool("javac"), "--release", "21", "-proc:none", "-encoding", "UTF-8", "-Xlint:all",
                    "-Werror", "-cp", jar, "-d", classes, *sorted(HERE.glob("*.java"))], check=True)
    subprocess.run([compiler, "-std=c++17", "-O2", "-static", "-shared", "-s", "-Wall", "-Wextra", "-Werror",
                    "-Wno-missing-field-initializers", "-Wno-unknown-pragmas", "-Wno-unused-parameter",
                    "-DNOMINMAX", "-D_WIN32_WINNT=0x0A00", "-Wl,--no-insert-timestamp,--image-base,0x180000000",
                    "-ffile-prefix-map=" + str(sgienv.REPO) + "=.", "-I", sgienv.REPO / "native",
                    "-I", include, "-I", include / "win32", HERE / "material.cpp", "-o", output / LIBRARY],
                   check=True, env=env)
    files = sorted(classes.rglob("*.class"))
    if not any(p.name == "MaterialLab.class" for p in files):
        raise RuntimeError("Incomplete build")
    with zipfile.ZipFile(output / CLIENT, "x") as archive:
        for p in files:
            name = p.relative_to(classes).as_posix()
            if not name.startswith("dev/spectralgi/material/"):
                raise RuntimeError(f"Unexpected class {name}")
            item = zipfile.ZipInfo(name)
            item.external_attr = 0o100644 << 16
            archive.writestr(item, p.read_bytes(), compress_type=zipfile.ZIP_DEFLATED, compresslevel=6)
    print(f"Built {CLIENT} ({len(files)} classes) and {LIBRARY}", flush=True)


# Keep overrides distinct from defaults so replay cannot silently ignore an option.
DEFAULTS = dict(material=230, quality="studio", roughness=None, water=0, pile=0, grain=0,
                azimuth=-43, altitude=34, plane=False, fill=44, point=(.5, .5), append=[])


def render_args(args):
    if args.input and args.input.is_dir():
        return [args.input.resolve()]
    settings = [args.material, args.quality, args.roughness or "-", args.water, args.pile, args.grain,
                args.azimuth, args.altitude, "plane" if args.plane else "sphere", args.fill, *args.point]
    files = ([args.input] if args.input else []) + args.append
    return [*map(str, settings), *(f.resolve() for f in files)]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", nargs="?", type=Path, help="graphics.sgi, a saved folder or its material.properties")
    parser.add_argument("--jar", type=Path, default=sgienv.JAR)
    parser.add_argument("--out", type=Path, default=sgienv.REPO / "build/materials", help="new comparisons")
    parser.add_argument("--lang", choices=["en", "zh"])
    parser.add_argument("--test", action="store_true", help="run CPU and offscreen UI checks")
    parser.add_argument("--screens", type=Path, help="new screenshot directory during --test")
    choice = parser.add_mutually_exclusive_group()
    choice.add_argument("--package", type=Path, help="write the two client files to a new folder")
    choice.add_argument("--client", type=Path, help="use an existing trusted client pair")
    batch = parser.add_argument_group("CPU comparison", argument_default=argparse.SUPPRESS)
    batch.add_argument("--render", action="store_true", default=False, help="render, or replay a saved comparison directory")
    batch.add_argument("--append", type=Path, action="append", help="additional .sgi stage source")
    batch.add_argument("--material", type=int, help="0–31 for a substrate, 230–237 for a metal")
    batch.add_argument("--quality", choices=("draft", "studio", "full"))
    batch.add_argument("--roughness", type=int, help="5–100 percent")
    for key in ("water", "pile", "grain"):
        batch.add_argument("--" + key, type=int, help="0–100 percent")
    batch.add_argument("--azimuth", type=int)
    batch.add_argument("--altitude", type=int)
    batch.add_argument("--fill", type=int)
    batch.add_argument("--plane", action="store_true")
    batch.add_argument("--point", type=float, nargs=2, metavar=("U", "V"),
                       help="normalized coordinates from top left")
    args = parser.parse_args()
    if not args.jar.is_file():
        parser.error("build the renderer first or provide --jar")
    if args.screens and not args.test:
        parser.error("--screens requires --test")
    if (args.input or args.render) and (args.package or args.test):
        parser.error("choose a rendering mode or a build/test mode")
    if args.input and args.input.name.lower() == "material.properties" and args.input.is_file():
        args.input = args.input.resolve().parent
    is_replay = args.input and args.input.is_dir()
    if not args.render or is_replay:
        if any(k in vars(args) for k in DEFAULTS):
            parser.error("studio overrides require --render without a saved comparison")
    args = argparse.Namespace(**(DEFAULTS | vars(args)))
    if args.roughness is not None and not 5 <= args.roughness <= 100:
        parser.error("--roughness is a percentage in [5, 100]")
    if args.material not in range(32) and args.material not in range(230, 238):
        parser.error("--material expects 0-31 or 230-237")
    if not all(0 <= x <= 100 for x in (args.water, args.pile, args.grain, args.fill)):
        parser.error("coverage and fill are percentages in [0, 100]")
    if args.pile and args.grain or args.material >= 230 and (args.pile or args.grain):
        parser.error("use pile or grain on a nonmetal only")
    if not -180 <= args.azimuth <= 180 or not -85 <= args.altitude <= 85:
        parser.error("expected azimuth in [-180,180] and altitude in [-85,85]")
    if not all(0 <= x < 1 for x in args.point):
        parser.error("expected normalized --point U V in [0,1)")
    jar = args.jar.resolve()
    examples = sgienv.REPO / "examples/packs"
    with tempfile.TemporaryDirectory(prefix="sgi-material-") as temp:
        scratch = Path(temp)
        if args.client:
            output = args.client.resolve()
        else:
            output = args.package.resolve() if args.package else scratch / "client"
            output.mkdir(parents=True, exist_ok=False)
            build(output, jar, scratch / "classes")
        if not all((output / f).is_file() for f in (CLIENT, LIBRARY)):
            parser.error("missing material client files")
        command = [tool("java"), "-Xmx1g", "-XX:ActiveProcessorCount=4", "--enable-native-access=ALL-UNNAMED",
                   "-Dsun.java2d.d3d=false", "-Dsun.java2d.opengl=false",
                   "-cp", os.pathsep.join(map(str, (output / CLIENT, jar)))]
        if args.test:
            command.extend(["-Xcheck:jni", "-Djava.awt.headless=true"])
            subprocess.run([*command, "dev.spectralgi.material.OpticsTest", output / LIBRARY,
                            HERE.parent / "conductors.csv"], check=True)
            if args.screens:
                args.screens.mkdir(parents=True, exist_ok=False)
            for lang in ([args.lang] if args.lang else ["en", "zh"]):
                screenshots = [args.screens / lang] if args.screens else []
                subprocess.run([*command, "-Dspectralgi.lab.lang=" + lang, "dev.spectralgi.material.LabTest",
                                output / LIBRARY, examples, scratch / lang, *screenshots], check=True)
        elif args.render:
            subprocess.run([*command, "-Djava.awt.headless=true", "dev.spectralgi.material.LabBatch",
                            output / LIBRARY, args.out.resolve(), *render_args(args)], check=True)
        elif not args.package:
            language = ["-Dspectralgi.lab.lang=" + args.lang] if args.lang else []
            start = [args.input.resolve()] if args.input else []
            subprocess.run([*command, *language, "dev.spectralgi.material.MaterialLab",
                            output / LIBRARY, examples, args.out.resolve(), *start], check=True)


if __name__ == "__main__":
    try:
        main()
    except subprocess.CalledProcessError as exc:
        sys.exit(exc.returncode)
    except (OSError, RuntimeError) as exc:
        sys.exit(str(exc))
