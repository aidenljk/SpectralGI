"""Install a SpectralGI build, including older builds used for in-game comparisons."""
import argparse
import filecmp
import json
from pathlib import Path
import re
import shutil
import tempfile
from zipfile import ZipFile


def mod_version(path, verify=False):
    with ZipFile(path) as jar:
        if verify and (bad := jar.testzip()):
            raise ValueError(f"Corrupt jar entry: {bad}")
        if "fabric.mod.json" not in jar.namelist():
            return None
        mod = json.loads(jar.read("fabric.mod.json"))
        return mod["version"] if mod.get("id") == "spectralgi" else None


def install(jar, game):
    mods = game / "mods"
    mods.mkdir(parents=True, exist_ok=True)
    # Stage on the destination volume. A failed copy must not leave Fabric with a partial jar.
    with tempfile.TemporaryDirectory(dir=mods, prefix=".sgi-") as work:
        staged = Path(work) / "new.part"
        shutil.copyfile(jar, staged)
        version = mod_version(staged, verify=True)
        if not version or not re.fullmatch(r"[A-Za-z0-9.+_-]+", version):
            raise ValueError(f"Not a versioned SpectralGI mod: {jar}")
        target = mods / f"spectralgi-{version}.jar"
        previous = []
        unchanged = False
        # Also handle the unversioned jar used in local development. Only move a file
        # after checking its Fabric id. Two builds can have the very same version.
        for old in sorted(mods.glob("*.jar")):
            name = old.name.lower()
            if name != "spectralgi.jar" and not name.startswith("spectralgi-"):
                continue
            old_version = mod_version(old)
            if old == target:
                if not old_version:
                    raise ValueError(f"Refusing to overwrite a different mod: {target}")
                if old_version == version and filecmp.cmp(old, staged, shallow=False):
                    unchanged = True
                    continue
            if old_version:
                previous.append(old)

        moved = []
        try:
            if previous:
                root = game / ".spectralgi/rollback"
                root.mkdir(parents=True, exist_ok=True)
                backup = Path(tempfile.mkdtemp(dir=root, prefix="mods-"))
                for old in previous:
                    moved.append((old.rename(backup / old.name), old))
            if not unchanged:
                staged.replace(target)
        except OSError:
            for saved, original in reversed(moved):
                saved.rename(original)
            raise
        if moved:
            print("Previous SpectralGI jars:", backup)
        return target


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    parser.add_argument("game", type=Path, help="Game directory containing mods/")
    args = parser.parse_args()
    print(install(args.jar, args.game))
