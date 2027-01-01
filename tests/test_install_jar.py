"""Exercise Fabric QA installation inside an isolated, temporary game."""
from pathlib import Path
from unittest.mock import patch
from zipfile import BadZipFile, ZipFile
import json
import os
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "tools" / "instance"))
import install_jar


ROOT = Path(__file__).resolve().parents[1]
VERSION = json.loads((ROOT / "src/main/resources/fabric.mod.json").read_text(encoding="utf-8"))["version"]


class InstallJarTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        self.game = self.root / "QA copy"
        self.mods = self.game / "mods"
        self.mods.mkdir(parents=True)
        self.jar = self.make(self.root / "input.jar", b"new")
        self.target = self.mods / f"spectralgi-{VERSION}.jar"

    @staticmethod
    def make(path, data, version=VERSION, mod_id="spectralgi"):
        with ZipFile(path, "w") as jar:
            jar.writestr("fabric.mod.json", json.dumps(dict(id=mod_id, version=version)))
            jar.writestr("payload", data)
        return path

    def test_rollback_keeps_previous_jar_with_same_version(self):
        previous = [self.make(self.mods / "spectralgi.jar", b"local"),
                    self.make(self.target, b"prior"),
                    self.make(self.mods / "spectralgi-0.5.0.jar", b"previous release", version="0.5.0"),
                    self.make(self.mods / "spectralgi-0.2.0.jar", b"legacy", version="0.2.0"),
                    self.make(self.mods / "spectralgi-0.1.0.jar", b"old", version="0.1.0")]
        contents = {p.name: p.read_bytes() for p in previous}
        other = self.make(self.mods / "spectralgi-extra.jar", b"api", mod_id="extension")
        old_bytes = other.read_bytes()
        for _ in range(2):
            self.assertEqual(install_jar.install(self.jar, self.game), self.target)
            self.assertEqual(self.target.read_bytes(), self.jar.read_bytes())
            self.assertEqual(other.read_bytes(), old_bytes)
            self.assertEqual(set(self.mods.iterdir()), {other, self.target})
            backups = list((self.game / ".spectralgi/rollback").glob("*/**/*.jar"))
            self.assertEqual(len(backups), len(previous))
            self.assertEqual(contents, {p.name: p.read_bytes() for p in backups})

    def test_failed_commit_restores_all_inputs(self):
        self.make(self.target, b"last working build")
        self.make(self.mods / "spectralgi.jar", b"unversioned")
        def files():
            return {p.name: p.read_bytes() for p in self.mods.iterdir()}

        before = files()
        with patch.object(os, "replace", side_effect=PermissionError("in use")):
            with self.assertRaises(PermissionError):
                install_jar.install(self.jar, self.game)
        self.assertEqual(files(), before)

    def test_invalid_input_and_different_mod_are_preserved(self):
        saved = self.make(self.target, b"unrelated", mod_id="other").read_bytes()
        with self.assertRaises(ValueError):
            install_jar.install(self.jar, self.game)
        self.jar.write_bytes(b"truncated")
        with self.assertRaises(BadZipFile):
            install_jar.install(self.jar, self.game)
        self.assertEqual(self.target.read_bytes(), saved)
        self.assertEqual(list(self.mods.iterdir()), [self.target])


if __name__ == "__main__":
    unittest.main()
