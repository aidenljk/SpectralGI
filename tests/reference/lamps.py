"""Independent RGB references for SpectralPackTest. Input the three original CIE tables."""
from argparse import ArgumentParser
from csv import reader
from math import fsum
from pathlib import Path
from solar_rgb import detector


def main():
    cli = ArgumentParser(description=__doc__)
    cli.add_argument("data", type=Path)
    directory = cli.parse_args().data
    grid, sensors = detector()
    assert grid == list(range(360, 831))
    for key, column, name in [("LEDs", 3, "LED-B3"), ("FLs", 11, "FL11"), ("HPs", 1, "HP1")]:
        with (directory / f"CIE_illum_{key}.csv").open(encoding="ascii") as file:
            rows = list(reader(file))
        assert [int(row[0]) for row in rows] == list(range(380, 781, 5))
        spd = [float(row[column]) for row in rows]
        # Midpoint quadrature at 0.002 nm, independently of curves.py.
        def color(sensor):
            def contribution(i):
                x = (i + .5) / 500
                k = int(x / 5)
                j = int(x) + 20
                power = spd[k] + (x / 5 - k) * (spd[k+1] - spd[k])
                return power * (sensor[j] + (x + 20 - j) * (sensor[j+1] - sensor[j]))
            return fsum(map(contribution, range(400 * 500))) / 500
        r, g, b = map(color, sensors)
        luma = .2126 * r + .7152 * g + .0722 * b
        print(name, *(f"{c/luma:.9f}" for c in (r, g, b)))


if __name__ == "__main__":
    main()
