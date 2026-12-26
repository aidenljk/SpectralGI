"""Check the CUDA rain film against a separate, double-precision edge solver."""
import argparse
import ctypes as c
from pathlib import Path

import numpy as np

from sea_transform import Driver, PTR, program


def terrain(n):
    rng = np.random.default_rng(80315 + n)
    solid = rng.integers(0, 12, size=(n, n)).astype(np.float32) * .25 + 64
    water = np.where(rng.random((n, n)) < .15, 65., -1.e6).astype(np.float32)
    solid[rng.random((n, n)) < .06] = -1.e6
    return np.stack([np.maximum(solid, water), water, np.zeros_like(solid), solid], axis=-1)


def reference(cells):
    # Scatter water along each single undirected edge. A receiving
    # column never forwards that water in the same iteration.
    roof, water, _, solid = np.moveaxis(cells.astype(np.float64), -1, 0)
    known = roof > -1.e5
    holds = known & (solid == roof) & (solid > water)
    q = holds.astype(np.float64)
    for _ in range(3):
        step = np.zeros_like(q)
        for a, b in ((np.s_[:-1, :], np.s_[1:, :]), (np.s_[:, :-1], np.s_[:, 1:])):
            diff = roof[a] - roof[b]
            level = np.abs(diff) <= .025
            move = np.where(level & holds[a] & holds[b], (q[a] - q[b]) / 8, 0)
            step[a] -= move
            step[b] += move
            for src, dst, drop in ((a, b, diff), (b, a, -diff)):
                drain = (drop > .025) | (level & ~holds[dst])
                out = np.where(drain & known[dst], (3 / 16) * q[src], 0.)
                step[src] -= out
                step[dst] += np.where(holds[dst] & (drop <= 1.125), out, 0.)
        q += step
        assert (q >= 0).all() and np.array_equal(q > 0, holds)
    return np.minimum(255, np.floor(64*q+.5)).astype(np.uint8)


def test(gpu, jar):
    gpu.call("cuModuleLoadData", c.byref(gpu.module), c.c_char_p(program(jar)))
    kernel = PTR()
    gpu.call("cuModuleGetFunction", c.byref(kernel), gpu.module, b"rainStorage")
    sizes = (1, 15, 16, 17, 31, 33, 192, 383, 384, 1024)
    src = PTR(gpu.alloc(max(sizes)**2 * 4))
    dst = PTR(gpu.alloc(max(sizes)**2 // 4 + 4))
    count = 0
    for n in sizes:
        h = terrain(n)
        gpu.call("cuMemcpyHtoD_v2", src, PTR(h.ctypes.data), c.c_size_t(h.nbytes))
        result = np.empty(n*n+16, np.uint8)
        gpu.call("cuMemsetD8_v2", dst, 239, c.c_size_t(result.size))
        side = c.c_int(n)
        args = (PTR * 3)(*(c.addressof(x) for x in (src, side, dst)))
        blocks = (n + 15) // 16
        gpu.call("cuLaunchKernel", kernel, blocks, blocks, 1, 22, 22, 1, 0, None, args, None)
        gpu.call("cuMemcpyDtoH_v2", PTR(result.ctypes.data), dst, c.c_size_t(result.size))
        assert (result[n*n:] == 239).all(), n
        np.testing.assert_array_equal(result[:n*n].reshape(n, n), reference(h))
        count += n*n
    print(f"PASS {count} rain storage values, partial tiles and output guards")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    driver = Driver()
    try:
        test(driver, parser.parse_args().jar)
    finally:
        driver.call("cuCtxDestroy_v2", driver.ctx)
