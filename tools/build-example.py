"""Compile an extension against the public mod jar, without Minecraft or Fabric on the class path."""
import argparse
import json
import shutil
import subprocess
import tempfile
import zipfile
from pathlib import Path

import sgienv


def main():
    root = Path(__file__).resolve().parents[1]
    cli = argparse.ArgumentParser(description=__doc__)
    examples = sorted(path.parent.name for path in (root / "examples").glob("*/fabric.mod.json"))
    cli.add_argument("example", choices=examples)
    cli.add_argument("--mod", type=Path, default=sgienv.JAR)
    cli.add_argument("--output", type=Path)
    cli.add_argument("--jdk", type=Path, default=sgienv.jdk())
    args = cli.parse_args()
    src = root / "examples" / args.example
    meta = src / "fabric.mod.json"
    desc = json.loads(meta.read_text(encoding="utf-8"))
    out = args.output or root / "build/examples" / (args.example + ".jar")
    if not args.mod.is_file() or args.mod.resolve() == out.resolve():
        cli.error("Choose an existing mod jar and a separate output file")
    javac = str(args.jdk / "bin/javac") if args.jdk else shutil.which("javac")
    if not javac:
        cli.error("Select a JDK with --jdk")
    out.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=out.parent) as temp:
        classes = Path(temp) / "classes"
        classes.mkdir()
        subprocess.run([javac, "-proc:none", "--release", "21", "-encoding", "UTF-8",
                        "-cp", str(args.mod), "-d", str(classes),
                        *map(str, sorted(src.rglob("*.java")))], check=True)
        archive = Path(temp) / "extension.jar"
        with zipfile.ZipFile(archive, "w", zipfile.ZIP_DEFLATED) as jar:
            jar.write(meta, "fabric.mod.json")
            for file in sorted((src / "META-INF").rglob("*")):
                if file.is_file():
                    jar.write(file, file.relative_to(src).as_posix())
            for file in sorted(classes.rglob("*.class")):
                jar.write(file, file.relative_to(classes).as_posix())
        archive.replace(out)
    print(desc["id"], out)


if __name__ == "__main__":
    main()
