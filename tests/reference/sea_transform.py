"""Check the packaged CUDA ocean transform against NumPy double precision."""
import argparse
import ctypes as c
import math
import os
from pathlib import Path
import struct
from zipfile import ZipFile

import numpy as np

N = 128
BANDS = 3
LAYERS = BANDS + 1
MIPS = (4*N*N-1)//3
PTR = c.c_void_p


class Grid(c.Structure):
    _fields_ = ([(v, PTR) for v in ("modes", "rows", "controls", "slopes")] +
                [(v, c.c_float) for v in ("speed", "wind_x", "wind_z", "scale")] +
                [("rate", c.c_int), ("time", c.c_float), ("history", PTR)])


def program(jar):
    with ZipFile(jar) as source:
        blob = source.read("native/windows-x86_64/pathtrace.sgm")
    magic, count = struct.unpack_from("<4sI", blob)
    assert magic == b"SGM1" and count in (5, 6, 7, 9)
    pos = 8
    part = None
    for i in range(count):
        size, = struct.unpack_from("<I", blob, pos)
        pos += 4
        if i == 4:
            part = blob[pos:pos+size]
        pos += size
    assert pos == len(blob)
    return part


class Driver:
    def __init__(self):
        self.library = c.WinDLL("nvcuda.dll") if os.name == "nt" else c.CDLL("libcuda.so.1")
        self.module = PTR()
        self.ctx = PTR()
        device = c.c_int()
        self.call("cuInit", 0)
        self.call("cuDeviceGet", c.byref(device), 0)
        self.call("cuCtxCreate_v2", c.byref(self.ctx), 0, device)

    def call(self, name, *args):
        value = getattr(self.library, name)(*args)
        if value:
            message = c.c_char_p()
            self.library.cuGetErrorString(value, c.byref(message))
            raise RuntimeError(name, value, message.value)

    def alloc(self, size):
        p = PTR()
        self.call("cuMemAlloc_v2", c.byref(p), c.c_size_t(4*size))
        return p.value

    def read(self, pointer, shape):
        a = np.empty(shape, np.float32)
        self.call("cuMemcpyDtoH_v2", PTR(a.ctypes.data), PTR(pointer), c.c_size_t(a.nbytes))
        return a.astype(np.float64)

    def launch(self, name, grid, blocks, threads, level=0):
        f = PTR()
        self.call("cuModuleGetFunction", c.byref(f), self.module, name.encode())
        arg = c.c_int(level)
        params = (PTR*2)(c.addressof(grid), c.addressof(arg))
        self.call("cuLaunchKernel", f, blocks, 1, 1, threads, 1, 1, 0, None, params, None)


def test(gpu, jar):
    assert c.sizeof(Grid) == 64
    gpu.call("cuModuleLoadData", c.byref(gpu.module), c.c_char_p(program(jar)))
    size = LAYERS*N*N
    g = Grid(gpu.alloc(4*size), gpu.alloc(4*size), gpu.alloc(LAYERS*(N+3)**2),
             gpu.alloc(4*BANDS*MIPS), 3.8, math.cos(.76), math.sin(.76), 1., 8, 0.,
             gpu.alloc(4*BANDS*N*N))
    for speed, heading, seconds, rate in ((3.8, .76, 0., 8), (3.8, .76, 31., 8),
                                          (11., -.45, 86000.125, 16), (0., 1., 91.36, 8)):
        g.speed, g.wind_x, g.wind_z = speed, math.cos(heading), math.sin(heading)
        g.time, g.rate = seconds, rate
        gpu.launch("seaModes", g, size//128, 128)
        gpu.launch("seaRows", g, LAYERS*N, N//2)
        gpu.launch("seaColumns", g, LAYERS*N, N//2)
        gpu.launch("seaBreakRows", g, BANDS*N, N//2)
        gpu.launch("seaBreakColumns", g, BANDS*N, N//2)
        gpu.launch("seaSlopes", g, BANDS*N*N//128, 128)
        for level in range(1, 8):
            gpu.launch("seaReduce", g, (BANDS*(N >> level)**2 + 127)//128, 128, level)
        modes = gpu.read(g.modes, (LAYERS, N, N, 4))
        weights = modes[..., 0] + 1j*modes[..., 1]
        angles = 2*np.pi*modes[..., 2]*(g.time/86400)
        direct = np.fft.ifft2(weights*np.exp(-1j*angles)).real*N*N
        # Independent complex transforms of signed travelling modes.
        # Detect reversed time/drift, conjugation and age-packing errors.
        nz, nx = np.meshgrid(np.fft.fftfreq(N)*N, np.fft.fftfreq(N)*N, indexing="ij")
        amplitude = weights[:BANDS] * (np.sinc(nx/N)*np.sinc(nz/N))**2
        omega = modes[:BANDS, :, :, 2] * (2*np.pi/86400)
        projected = (nx*g.wind_x + nz*g.wind_z) / np.array([109, 25, 6])[:, None, None]
        relative = omega - .025 * g.speed * 2*np.pi * projected
        history = gpu.read(g.history, (BANDS, N, N, 4))
        peak = 0.
        for sample in range(4):
            phase = np.exp(1j*(relative * .275 * sample - omega * g.time))
            reduced = np.fft.ifft2(amplitude * phase * omega**2 / 9.80665).real*N*N
            peak = max(peak, np.max(np.abs(history[..., sample]-reduced)))
        assert peak < 3.e-6, (peak, speed, seconds)
        padded = np.pad(direct, ((0, 0), (1, 2), (1, 2)), mode="wrap")
        surface = gpu.read(g.controls, padded.shape)
        error = np.max(np.abs(surface-padded))
        assert error < 1.e-6, (error, speed, seconds)
        np.testing.assert_array_equal(surface[:, 0], surface[:, N])
        np.testing.assert_array_equal(surface[:, -2:], surface[:, 1:3])
        np.testing.assert_array_equal(surface[:, :, 0], surface[:, :, N])
        np.testing.assert_array_equal(surface[:, :, -2:], surface[:, :, 1:3])
        if speed:
            assert np.std(direct[0]) > .004 and np.std(direct[1]) > .004
            assert np.std(direct[3]) < np.std(direct[2])
        else:
            assert np.max(np.abs(direct)) == 0
        # Convolution of cubic B-splines at integer knots. The derivative
        # operates on one axis while the other uses a [1,4,1]/6 stencil.
        h = direct[:BANDS]
        def difference(v, axis):
            return (np.roll(v, -1, axis)-np.roll(v, 1, axis))*.5

        def smooth(v, axis):
            return (np.roll(v, -1, axis)+4*v+np.roll(v, 1, axis))/6
        density = N/np.array([109., 25., 6.])[:, None, None]
        dx = density*difference(smooth(h, 1), 2)
        dz = density*difference(smooth(h, 2), 1)
        mip = np.stack((dx, dz, dx**2+dz**2), axis=-1)
        table = gpu.read(g.slopes, (BANDS, MIPS, 4))
        worst = 0.
        pos = 0
        for level in range(8):
            width = N >> level
            end = pos+width*width
            actual = table[:, pos:end, :3].reshape(mip.shape)
            worst = max(worst, np.max(np.abs(mip-actual)))
            assert np.min(actual[..., 2]-np.sum(actual[..., :2]**2, axis=-1)) > -1.e-7
            if width > 1:
                mip = mip.reshape(BANDS, width//2, 2, width//2, 2, 3).mean((2, 4))
            pos = end
        print(f"wind {speed} time {g.time} rate {rate} max height error {error:.8g} slope moments {worst:.8g} "
              f"acceleration {peak:.8g}")
        assert pos == MIPS and worst < 3.e-6


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    driver = Driver()
    try:
        test(driver, parser.parse_args().jar)
        print("PASS inverse transforms, four crest ages, borders and all eight slope levels")
    finally:
        driver.call("cuCtxDestroy_v2", driver.ctx)
