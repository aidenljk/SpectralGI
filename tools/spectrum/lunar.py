"""Check the broadband lunar envelope against NIST JRES 118.020, Table 1.

The lunar irradiances (microwatts / m² / nm) are one observation above
the atmosphere. Approximate the spectrograph by a 3 nm FWHM Gaussian.
The ratio to TSIS-1 (watts / m² / nm) is in parts per million.
"""
import math
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SOURCE = ROOT / "native/atmosphere/measurements.h"
SOLVER = ROOT / "native/sky_solver.cu"
# Cramer, Lykke, Woodward and Smith, https://doi.org/10.6028/jres.118.020
# Restrict to readings that lie inside the measured solar spectrum.
SAMPLES = ((449.7, 2.348), (499.9, 2.395), (550.0, 2.633), (600.2, 2.669),
           (650.1, 2.598), (702.8, 2.474), (750.0, 2.314))


def ratio(solar, nm, moon):
    sigma = 3 / math.sqrt(8 * math.log(2))
    kernel = [math.exp(-.5 * ((360 + i/40 - nm)/sigma)**2) for i in range(len(solar))]
    sunlight = math.fsum(w * v for w, v in zip(kernel, solar)) / math.fsum(kernel)
    return moon / sunlight


def check():
    values = SOURCE.read_text(encoding="ascii").split("sun[]={", 1)[1].split("}", 1)[0]
    solar = [int(v) / 20000 for v in re.findall(r"\d+", values)]
    solver = SOLVER.read_text(encoding="utf-8").split("SG float lunarRatio(", 1)[1]
    nodes = [round(ratio(solar, nm, moon), 5) for nm, moon in SAMPLES]
    if len(solar) != 18801:
        raise ValueError("Invalid solar data")
    for name, expected in (("knots", [nm for nm, _ in SAMPLES]), ("ratio", nodes)):
        block = solver.split(name + "[]={", 1)[1].split("}", 1)[0]
        compiled = [float(v.strip().removesuffix("f")) for v in block.split(",")]
        if compiled != expected:
            raise ValueError(f"Expected lunar {name}: {expected}, got {compiled}")
    print("Lunar irradiance ratios (ppm):", *nodes)


if __name__ == "__main__":
    check()
