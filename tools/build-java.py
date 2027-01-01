"""Compile the Fabric 1.21.1 mod against named Yarn, then remap it to production intermediary names.

Use Python 3.10+ and a JDK 21+. The development instance (see sgienv.py) supplies the game and
classpath. The compiler downloads pinned public Fabric mapping and remapper artifacts into the cache.
"""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
from urllib.request import urlopen
from zipfile import ZipFile, ZIP_DEFLATED

import sgienv
from instance.install_jar import install

ROOT = Path(__file__).resolve().parents[1]
FABRIC = "https://maven.fabricmc.net/net/fabricmc/"
ARTIFACTS = {
    "yarn": ("yarn/1.21.1+build.3/yarn-1.21.1+build.3-v2.jar",
             "4ec570889585cb958b7d3c9dd94ce4064b16ab797dffec152bc8486c59a4010b"),
    "intermediary": ("intermediary/1.21.1/intermediary-1.21.1-v2.jar",
                     "e8bd6a4c39e235ee2dc73063558610775c72a2572fa0c6b32915b149074012a6"),
    "remapper": ("tiny-remapper/0.10.4/tiny-remapper-0.10.4-fat.jar",
                 "aff82c3e052d031be8cba33f97a5e4d1b0098f6a9e942f4457706f751b4032b2"),
}


def artifacts(cache):
    for name, (suffix, digest) in ARTIFACTS.items():
        path = cache / (name + ".jar")
        if not path.is_file() or hashlib.sha256(path.read_bytes()).hexdigest() != digest:
            with urlopen(FABRIC + suffix, timeout=100) as response:
                data = response.read()
            if hashlib.sha256(data).hexdigest() != digest:
                raise RuntimeError(f"Fabric artifact digest mismatch: {name}")
            path.write_bytes(data)
        if name != "remapper":
            with ZipFile(path) as z:
                (cache / (name + ".tiny")).write_bytes(z.read("mappings/mappings.tiny"))


def via_argfile(tool, arguments, cwd):
    argfile = cwd / "java-args.txt"
    argfile.write_text("".join('"' + str(a).replace("\\", "/").replace('"', '\\"') + '"\n'
                               for a in arguments), encoding="utf-8")
    subprocess.run([str(tool), "@" + str(argfile)], check=True)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--instance", type=Path, default=sgienv.instance())
    p.add_argument("--cache", type=Path, default=sgienv.deps() / "java")
    p.add_argument("--jdk", type=Path, default=sgienv.jdk())
    p.add_argument("--out", type=Path, default=sgienv.JAR)
    p.add_argument("--deploy", action="store_true", help="also copy the result into this instance's mods directory")
    p.add_argument("--classes-only", action="store_true", help="development packaging before building native resources")
    args = p.parse_args()
    cache, instance, output = args.cache.resolve(), args.instance.resolve(), args.out.resolve()
    cache.mkdir(parents=True, exist_ok=True)
    artifacts(cache)
    jdkbin = args.jdk / "bin" if args.jdk else None
    java = str(jdkbin / "java") if jdkbin else shutil.which("java")
    javac = str(jdkbin / "javac") if jdkbin else shutil.which("javac")
    if not java or not javac:
        raise RuntimeError("Select a JDK with --jdk")
    base = instance / "runtime/versions/1.21.1/client.jar"
    if hashlib.sha1(base.read_bytes()).hexdigest() != "30c73b1c5da787909b2f73340419fdf13b9def88":
        raise RuntimeError("This build requires Mojang's 1.21.1 client.jar")
    libraries = sorted(j for j in (instance / "runtime/libraries").rglob("*.jar")
                       if "natives-" not in j.name and not j.name.startswith("intermediary-"))
    if not any(j.name.startswith("sponge-mixin") for j in libraries):
        raise RuntimeError("Fabric Loader and Sponge Mixin are missing from the instance libraries")
    with tempfile.TemporaryDirectory(prefix="compile-", dir=cache) as tmp:
        work = Path(tmp)
        def remap(src, dst, mapping, source_ns, dest_ns, dependencies):
            via_argfile(java, ["-Xmx2G", "-jar", cache/"remapper.jar", src, dst, cache/(mapping+".tiny"),
                               source_ns, dest_ns, *dependencies, "--ignoreConflicts"], work)

        inter, named = cache/"mc-inter.jar", cache/"mc-named.jar"
        if not inter.is_file():
            remap(base, work/"inter.jar", "intermediary", "official", "intermediary", libraries)
            (work/"inter.jar").replace(inter)
        if not named.is_file():
            remap(inter, work/"named.jar", "yarn", "intermediary", "named", libraries)
            (work/"named.jar").replace(named)
        classes = work/"classes"
        classes.mkdir()
        sources = sorted((ROOT/"src/main/java").rglob("*.java"))
        via_argfile(javac, ["-proc:none", "--release", "21", "-encoding", "UTF-8", "-cp",
                             os.pathsep.join(map(str, [named, *libraries])), "-d", classes, *sources], work)
        resources = ROOT/"src/main/resources"
        if not args.classes_only:
            for filename in ("spectralgi.dll", "pathtrace.sgm"):
                if not (resources/"native/windows-x86_64"/filename).is_file():
                    raise RuntimeError("Build native resource first: " + filename)
        with ZipFile(work/"dev.jar", "w", ZIP_DEFLATED) as z:
            native = resources/"native/windows-x86_64"
            index = []
            for folder in (classes, resources):
                for f in sorted(folder.rglob("*")):
                    if f.is_file():
                        entry = f.relative_to(folder).as_posix()
                        if f.parent == native and f.suffix in (".dll", ".sgm"):
                            # Hash the exact bytes written to the jar. On warm starts the
                            # loader hashes each cached file once, without inflating a
                            # second copy from the jar. Old and unpacked builds still work.
                            digest = hashlib.sha256()
                            with f.open("rb") as src, z.open(entry, "w") as dst:
                                while block := src.read(1 << 20):
                                    digest.update(block)
                                    dst.write(block)
                            index.append(f"{f.name}={digest.hexdigest()}\n")
                        else:
                            z.write(f, entry)
            if index:
                z.writestr("native/windows-x86_64/cache.properties", "".join(index).encode("ascii"))
        remap(work/"dev.jar", work/"prod.jar", "yarn", "named", "intermediary", [named, *libraries])
        output.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(work/"prod.jar", output)
        if args.deploy:
            install(output, instance/".minecraft")
    print(output)

if __name__ == "__main__":
    main()
