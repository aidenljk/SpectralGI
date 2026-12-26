"""Bake a reproducible selection of USGS splib07a spectra. No dependencies or game required."""
import argparse
from bisect import bisect_left
import hashlib
from math import fsum, isfinite
from pathlib import Path
import re
import sys
import urllib.request
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "spectrum"))
import observer


ASSETS = observer.SOURCE.parent
URL = ("https://www.sciencebase.gov/catalog/file/get/586e8c88e4b0f5ce109fccae"
       "?f=__disk__a7%2F4f%2F91%2Fa74f913e0b7d1b8123ad059e52506a02b75a2832")
SHA = "d232645740869a82aafcad5839448c50b1dc72965ce042d1374f29b7a798a91c"
# Stable codes shared with api/Pigment.java and the material word in saved scenes.
SAMPLES = [
    ("OAK", 21769, "Oak_Oak-Leaf-1_fresh_ASDFRa_AREF"),
    ("SPRUCE", 21072, "Engelmann-Spruce_ES-Needls-1_ASDFRa_AREF"),
    ("PINE", 21532, "Lodgepole-Pine_LP-Needles-1_ASDFRa_AREF"),
    ("DRY_OAK", 21778, "Oak_Oak-Leaf-2_dried_ASDFRa_AREF"),
    ("DRY_GRASS", 21213, "Grass_Golden_Dry_GDS480_ASDFRa_AREF"),
    ("PINE_WOOD", 20779, "Wood_Beam_GDS363_Nw_Pine_2X4_ASDFRa_AREF"),
    ("WEATHERED_CEDAR", 18512, "Cedar_Shake_GDS359_MedWeathr_ASDFRa_AREF"),
    ("BRICK", 18359, "Brick_GDS353_Building_MedRed_ASDFRa_AREF"),
    ("CONCRETE", 18568, "Concrete_GDS375_Lt_Gry_Road_ASDFRa_AREF"),
    ("CALCITE", 2257, "Calcite_GDS304_75-150um_ASDFRb_AREF"),
    ("QUARTZ", 9344, "Quartz_HS32.3B_ASDFRc_AREF"),
    ("SAND", 13218, "Sand_DWO-3-DEL2ar1_no_oil_ASDFRa_AREF"),
    ("WET_SAND", 13234, "Sand_DWO-3-DEL2ar2_wet_noOil_ASDFRa_AREF"),
    ("SNOW", 13518, "Melting_snow_mSnw01a_ASDFRa_AREF"),
    ("CARBON_BLACK", 2320, "Carbon_Black_GDS68_ASDFRa_AREF"),
    ("MALACHITE", 6689, "Malachite_HS254.1B_ASDFRb_AREF"),
    ("LAZURITE", 18886, "Lazurite_GDS792_RussianPrem_ASDFRa_AREF"),
    ("YELLOW_OCHRE", 20810, "Yellow_ochre_GDS794_Germany_ASDFRa_AREF"),
    ("BURNT_SIENNA", 18852, "Italian_burnt_sienna_GDS812_ASDFRa_AREF"),
    ("UMBER", 18999, "Natural_umber_GDS809_(raw)_ASDFRa_AREF"),
    ("WHITE_COTTON", 18587, "Cotton_Fabric_GDS437_White_ASDFRa_AREF"),
    ("LICHEN", 21505, "Lichen_Xanthoparmelia-1_ASDFRb_AREF"),
    ("RUST", 20024, "Rusted_Tin_Can_GDS378_MV99-6_ASDFRa_AREF"),
    ("CINDER_BLOCK", 18548, "Cinder_Block_GDS356_Lg_Grey_ASDFRa_AREF"),
    ("QUARTZ_SAND", 9302, "Quartz_GDS74_Sand_Ottawa_BECKc_AREF"),
    ("BASALT", 13145, "Pyroxene_Basalt_CU01-20A_ASDFRa_AREF"),
    ("TUFF", 12553, "Hydrated_Volc_Tuff_CU01-4A_ASDFRc_AREF"),
    ("GREEN_REED", 21863, "P.austr._DWO-3-DEL-2b_grn.a_ASDFRa_AREF"),
    ("GERANIUM", 21102, "Flower_Geranium-1_Red-Orange_ASDFRa_AREF"),
    ("PETUNIA", 21120, "Flower_Petunia-1_Pink_ASDFRa_AREF"),
    ("PANSY", 21111, "Flower_Pansy-1_Yellow_ASDFRa_AREF"),
]
CREDITS = """SpectralGI reflectance references

Kokaly, R.F., Clark, R.N., Swayze, G.A., Livo, K.E., Hoefen, T.M., Pearson, N.C.,
Wise, R.A., Benzel, W.M., Lowers, H.A., Driscoll, R.L., and Klein, A.J. (2017).
USGS Spectral Library Version 7 Data. U.S. Geological Survey data release.
https://doi.org/10.5066/F7RR1WDJ
Splib07a ASCII archive, https://data.usgs.gov/datacatalog/data/USGS%3A586e8c88e4b0f5ce109fccae
CC0 1.0 Universal, https://creativecommons.org/publicdomain/zero/1.0/

Selected absolute reflectances (AREF). ASD sample centres rounded to the nominal nm.
The Ottawa quartz sand measurement is linearly interpolated on the original Beckman
grid. The CSV holds unsigned reflectance codes from 0 to 65535 at 360 through 830 nm.
The 1 nm spacing is a sampling interval, not the optical resolution of the instrument.
The mapping to blocks and texture matches is a model by SpectralGI. These are not
measured directional BRDFs, transmittances, or endorsements by the original authors.
CIE observer credits and terms for the derived reference RGB are in observer.txt.

code  name              record  file (splib07a_*.txt)
"""


def archive(path, fetch):
    if fetch and not path.exists():
        with urllib.request.urlopen(URL, timeout=120) as stream:
            raw = stream.read(25_000_000)
        if hashlib.sha256(raw).hexdigest() != SHA:
            raise ValueError("Unexpected USGS download")
        path.parent.mkdir(exist_ok=True, parents=True)
        path.write_bytes(raw)
    if hashlib.sha256(path.read_bytes()).hexdigest() != SHA:
        raise ValueError("Expected the original splib07a ASCII archive")
    with zipfile.ZipFile(path) as z:
        files = {Path(s).name: s for s in z.namelist() if "errorbars" not in s and s.endswith(".txt")}

        def rows(stem, record=None):
            lines = z.read(files["splib07a_" + stem + ".txt"]).decode("ascii").splitlines()
            if record and int(re.search(r"Record=\s*(\d+)", lines[0])[1]) != record:
                raise ValueError(f"Wrong record for {stem}")
            return list(map(float, lines[1:]))

        asd = rows("Wavelengths_ASD_0.35-2.5_microns_2151_ch", 23)
        if len(asd) != 2151 or any(abs(x * 1000 - i - 350) > .001 for i, x in enumerate(asd)):
            raise ValueError("Unexpected ASD bands")
        beck = [x * 1000 for x in rows("Wavelengths_BECK_Beckman_0.2-3.0_microns")]
        if not all(a < b for a, b in zip(beck, beck[1:])):
            raise ValueError("Invalid Beckman grid")

        def valid(v):
            if not (isfinite(v) and 0 <= v <= 1):
                raise ValueError(f"Gap or invalid reflectance in {stem}")
            return v

        columns = []
        for name, record, stem in SAMPLES:
            data = rows(stem, record)
            if "_BECK" in stem:
                if len(data) != len(beck) or beck[0] > 360 or beck[-1] < 830:
                    raise ValueError("Incomplete Beckman data")
                spectrum = []
                for nm in range(360, 831):
                    i = bisect_left(beck, nm)
                    t = (nm - beck[i - 1]) / (beck[i] - beck[i - 1])
                    spectrum.append((1 - t) * valid(data[i - 1]) + t * valid(data[i]))
            else:
                if len(data) != len(asd) or "_ASDFR" not in stem:
                    raise ValueError("Incomplete ASD data")
                spectrum = list(map(valid, data[10:481]))
            columns.append([round(v * 65535) for v in spectrum])
        return columns


def reference(column, sensor):
    # Integral of two linear interpolants on each unit interval, including the cross term.
    def channel(response):
        return fsum((2 * a + b) * c + (a + 2 * b) * d
                    for a, b, c, d in zip(column, column[1:], response, response[1:])) / (6 * 65535)
    xyz = [channel(c) for c in zip(*sensor)]
    y, white = observer.constants(sensor)
    return [fsum(a * b for a, b in zip(row, xyz)) / (y * w) for row, w in zip(observer.WEIGHTS, white)]


def generate(data):
    names = [s[0] for s in SAMPLES]
    if len(data) != len(names) or not 0 < len(data) <= 31 or len(set(names)) != len(names):
        raise ValueError("Bad pigment catalogue")
    grid = ["nm," + ",".join(names)]
    grid += [",".join(map(str, (i, *row))) for i, row in enumerate(zip(*data), 360)]
    credits = [CREDITS.rstrip()]
    file = ["#pragma once", "// Generated by tools/materials/pigments.py. See assets/spectralgi/pigments.txt.",
            "// USGS splib07a https://doi.org/10.5066/F7RR1WDJ (CC0 1.0).",
            "#if defined(__CUDACC__) || defined(__CUDACC_RTC__)", "#define SG_SAMPLE static __device__ const",
            "#else", "#define SG_SAMPLE static constexpr", "#endif",
            f"SG_SAMPLE unsigned short sampleCodes[{len(names)}][471]={{"]
    sensor = observer.samples()
    constants = []
    for i, ((name, record, stem), column) in enumerate(zip(SAMPLES, data), 1):
        credits.append(f"{i:4}  {name:<16}  {record:6}  {stem}")
        file.append("    { // " + name)
        file.extend("        " + ",".join(map(str, column[x:x+16])) + "," for x in range(0, 471, 16))
        file.append("    },")
        rgb = reference(column, sensor)
        # A valid reflectance may lie outside the linear sRGB cube. Only
        # constraints with a positive denominator can limit the mixture.
        def reciprocal(x):
            return 1 / x if x > 0 else 0
        fmt = lambda xs: "{" + ",".join(f"{x:.10f}f" for x in xs) + "}"
        constants.append("    {" + ",".join([fmt(rgb), fmt(reciprocal(x) for x in rgb),
                                           fmt(reciprocal(1 - x) for x in rgb)]) + "},")
        print(f"{i:2} {name:<16} {fmt(rgb)}")
    file.extend(["};", "// Derived CIE 1931 2 degree integrals and reciprocals. CIE 2019, CC BY-SA 4.0.",
                 "// https://doi.org/10.25039/CIE.DS.xvudnb9b https://creativecommons.org/licenses/by-sa/4.0/",
                 f"SG_SAMPLE Reference references[{len(names)}]={{", *constants, "};", "#undef SG_SAMPLE"])
    return {path: "\n".join(lines) + "\n" for path, lines in [
        (ASSETS / "pigments.csv", grid), (ASSETS / "pigments.txt", credits),
        (observer.ROOT / "native/pigment_data.h", file)]}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path, help="USGS ASCIIdata_splib07a.zip")
    parser.add_argument("--fetch", action="store_true", help="Fetch the original archive once, checking SHA-256")
    parser.add_argument("--check", action="store_true", help="Verify committed tables without rewriting them")
    args = parser.parse_args()
    for target, text in generate(archive(args.archive, args.fetch)).items():
        if args.check:
            if target.read_text(encoding="ascii") != text:
                raise SystemExit(f"Outdated table in {target}")
        else:
            target.write_text(text, encoding="ascii", newline="\n")
