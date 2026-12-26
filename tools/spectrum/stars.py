"""Build the small HYG subset used by SpectralGI. No network access during mod builds."""
from pathlib import Path
import argparse
import csv
import hashlib
import math
import struct
import urllib.request

REVISION = "c7f7f883fe678cc7680169a50ccd7dcc49b060ce"
FILENAME = "hygdata_v41.csv"
URL = f"https://raw.githubusercontent.com/astronexus/HYG-Database/{REVISION}/hyg/CURRENT/{FILENAME}"
SHA256 = "d9f69fd86bbf90a4e4d52b4c5c53eacfa6dfc0bfdef85bfd94f095e0bebe4ebd"
TARGET = Path(__file__).resolve().parents[2] / "src/main/resources/assets/spectralgi/hyg.bin"
LIMIT = 6.5


def catalogue(path):
    if hashlib.sha256(path.read_bytes()).hexdigest() != SHA256:
        raise ValueError(f"Unexpected contents in {path}")
    stars = bytearray()
    missing = 0
    with path.open(encoding="utf-8", newline="") as source:
        for row in csv.DictReader(source):
            magnitude = float(row["mag"])
            if row["id"] == "0" or magnitude > LIMIT:
                continue
            ra, dec = float(row["rarad"]), float(row["decrad"])
            if not row["ci"]:
                missing += 1
            colour = float(row["ci"] or .65)
            if not (0 <= ra < math.tau and abs(dec) <= math.pi / 2
                    and -2 <= magnitude <= LIMIT and -.4 <= colour <= 4):
                raise ValueError(f"Invalid HYG row {row['id']}")
            stars.extend(struct.pack("<4f", ra, dec, magnitude, colour))
    count = len(stars) // 16
    if (count, missing) != (8920, 40):
        raise ValueError("Unexpected catalogue size or missing B-V fields")
    print(f"{count} stars through V={LIMIT}, {missing} missing B-V values")
    return struct.pack("<4sIII", b"SGST", 1, count, 0) + stars


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path, help="Scratch directory for the pinned HYG CSV")
    parser.add_argument("--fetch", action="store_true", help="Download the CSV if missing")
    action = parser.add_mutually_exclusive_group(required=True)
    action.add_argument("--write", action="store_true")
    action.add_argument("--check", action="store_true")
    args = parser.parse_args()
    source = args.directory / FILENAME
    if args.fetch and not source.exists():
        source.parent.mkdir(parents=True, exist_ok=True)
        with urllib.request.urlopen(URL, timeout=120) as response:
            data = response.read(34_000_000)
        if hashlib.sha256(data).hexdigest() != SHA256:
            raise ValueError("Downloaded CSV does not match the pinned HYG 4.1 snapshot")
        source.write_bytes(data)
    output = catalogue(source)
    if args.write:
        TARGET.write_bytes(output)
    elif TARGET.read_bytes() != output:
        raise ValueError(f"Regenerate {TARGET} with --write")
    print(f"{TARGET.name} {len(output)} bytes sha256 {hashlib.sha256(output).hexdigest()}")


if __name__ == "__main__":
    main()
