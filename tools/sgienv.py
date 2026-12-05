"""Locations of everything the build and the tools need outside the repository.

Each setting is looked up as the environment variable SPECTRALGI_<NAME>, then as the line `<name>=<value>` of
local.properties in the repository root, then falls back to its default. See local.properties.example.
"""
import json
import os
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
# The mod version lives in fabric.mod.json; the jar is named after it.
VERSION = json.loads((REPO / "src/main/resources/fabric.mod.json").read_text(encoding="utf-8"))["version"]
JAR = REPO / f"build/libs/spectralgi-{VERSION}.jar"
NATIVE_RESOURCES = REPO / "src/main/resources/native/windows-x86_64"


def _local():
    values = {}
    file = REPO / "local.properties"
    if file.is_file():
        for line in file.read_text(encoding="utf-8-sig").splitlines():
            line = line.strip()
            if line and not line.startswith("#") and "=" in line:
                key, value = line.split("=", 1)
                values[key.strip()] = value.strip()
    return values


def setting(name, default=None):
    return os.environ.get("SPECTRALGI_" + name.upper()) or _local().get(name) or default


def directory(name, default):
    return Path(setting(name, str(default))).expanduser().resolve()


def deps():
    """Downloaded build dependencies: sdk/, libs/, java/, msvc/."""
    return directory("deps", REPO / ".deps")


def instance():
    """The development game instance (runtime/ and .minecraft/)."""
    return directory("instance", deps() / "instance")


def jdk():
    value = setting("jdk") or os.environ.get("JAVA_HOME")
    return Path(value) if value else None
