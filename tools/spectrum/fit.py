"""Fit four-wavelength sampling rules to the camera response. Only needed to refit the checked-in table."""
import os

os.environ["OPENBLAS_NUM_THREADS"] = "1"
from pathlib import Path
import numpy as np
from scipy.optimize import linprog
from scipy.sparse import csc_matrix

import observer

# Sample the same piecewise-linear observer as the renderer.
_NODES = observer.samples()
_Y, _WHITE = observer.constants(_NODES)
_XYZ = np.asarray(_NODES)


def response(wavelength):
    x = np.asarray(wavelength) - 360
    if np.any((x < 0) | (x > 470)):
        raise ValueError("Packet outside the observer grid")
    i = np.minimum(x.astype(int), 469)
    xyz = _XYZ[i] + (x - i)[..., None] * (_XYZ[i+1] - _XYZ[i])
    return (xyz @ np.asarray(observer.WEIGHTS).T) / (np.asarray(_WHITE) * _Y)


def features(wavelength):
    t = (wavelength - 545)/135
    bands = [.19*np.exp(-.5*((wavelength-m)/25)**2) for m in np.arange(430,675,35)]
    return np.stack([np.ones_like(t), .56*t, .39*t*t] + bands, axis=-1)


def fit():
    """Candidate weights minimize a training error. A separate sparse LP preserves the integral
    of every 1 nm interval, including those in the extreme tails of the matching functions."""
    n, eta = 470, .00075
    rng = np.random.default_rng(5701)
    centers = 360.5 + np.arange(n)
    rgb = response(centers)
    norm = np.linalg.norm(rgb, axis=1)
    q = rgb @ np.array([.26, .42, .32])
    q /= q.sum()
    q = q*.999 + .001/n
    v = (features(centers)[:,:,None] * rgb[:,None,:]).reshape(n,-1)
    target = v.sum(0)
    v = v / q[:,None]
    # A term proportional to the single-lane second moment discourages
    # solutions with high variance when the path terminates secondary lanes.
    h = v @ v.T + np.diag(np.square(norm/q)*4*eta)
    b = v @ target
    candidates = []
    for _ in range(8):
        u = rng.random((32768,4))
        u[:18500] = (u[:18500]+np.arange(4))/4
        ids = np.searchsorted(q.cumsum(), u)
        ids[18500:22500,0] = rng.integers(n, size=4000)
        ids = ids[np.all(np.diff(np.sort(ids, axis=1), axis=1)>0, axis=1)]
        # Equality constrained quadratic solve for four masses adding to 1.
        mat = h[ids[:,:,None],ids[:,None,:]]
        rhs = np.stack([b[ids], np.ones_like(ids, dtype=float)], axis=2)
        a = np.linalg.solve(mat, rhs)
        weights = a[:,:,0] + a[:,:,1]*((1-a[:,:,0].sum(1))/a[:,:,1].sum(1))[:,None]
        good = weights.min(1) > .01
        candidates.append((ids[good], weights[good]))
        candidates.append((ids[~good], np.full((np.sum(~good),4), .25)))
    candidates.append((np.tile(np.arange(n)[:,None],(1,4)), np.full((n,4),.25)))
    ids = np.concatenate([a for a, _ in candidates])
    m = np.concatenate([b for _, b in candidates])
    loss = np.sum(m * (np.einsum("bik,bk->bi", h[ids[:,:,None],ids[:,None,:]], m)
                       - 2*b[ids]), axis=1) + np.sum(target**2)
    a = csc_matrix((m.ravel(), ids.ravel(), np.arange(0,4*len(ids)+4,4)), shape=(n,len(ids)))
    result = linprog(loss, A_eq=a, b_eq=q, method="highs-ds")
    if not result.success or np.max(abs(a@result.x/q-1)) > 1e-8:
        raise RuntimeError("LP did not preserve the spectral measure")
    keep = result.x>0
    return centers[ids[keep]]-.5, m[keep]/q[ids[keep]], result.x[keep]


# A 24-bit variate reserves two bits for the uniform hero rotation.
SLOTS, WIDTH, MINIMUM = 512, 8192, 32
TOTAL = SLOTS * WIDTH


def aliases(p):
    """Integer Walker alias table. Each lookup consumes exactly the 22 remaining bits."""
    if len(p) > SLOTS or len(p)*MINIMUM > TOTAL or np.any(p <= 0) or abs(p.sum()-1) > 1e-9:
        raise ValueError("Sampling table capacity")
    # The base distribution must itself satisfy the importance sampler's
    # support bound. Start from floored counts, then assign spare tickets
    # by largest remainder. In the rare overfull case take a ticket from
    # the most overrepresented eligible rule until the budget is exact.
    target = p*TOTAL
    k = np.maximum(MINIMUM, np.floor(target).astype(int))
    missing = TOTAL-int(k.sum())
    if missing > 0:
        k[np.argsort(k-target, kind="stable")[:missing]] += 1
    for _ in range(-missing):
        k[np.where(k > MINIMUM, k-target, -np.inf).argmax()] -= 1
    if k.sum() != TOTAL or min(k) < MINIMUM:
        raise ArithmeticError("Invalid spectral ticket allocation")
    rem = np.pad(k, (0,SLOTS-len(k)))
    cells = np.empty(SLOTS, dtype=int)
    small = [i for i,x in enumerate(rem) if x < WIDTH]
    big = [i for i,x in enumerate(rem) if x >= WIDTH]
    while small:
        i, j = small.pop(), big.pop()
        cells[i] = (j << 16) | rem[i]
        rem[j] -= WIDTH-rem[i]
        (small if rem[j] < WIDTH else big).append(j)
    for i in big:
        assert rem[i] == WIDTH
        cells[i] = (i << 16) | WIDTH
    return cells, k/TOTAL


def write(output, intervals, w, p):
    cells, masses = aliases(p)
    # Match the actual discrete probability of a rule after rounding.
    w = w * (p/masses)[:,None]
    recovered = np.bincount((intervals-360).astype(int).ravel(), (masses[:,None]*w).ravel())
    assert len(recovered) == 470 and np.max(np.abs(recovered-1)) < 1e-8
    # Signs choose which lanes mirror the within-interval coordinate. This
    # couples nearby spectral variations without changing any marginal.
    diff = (response(intervals+1) - response(intervals))*w[:,:,None]
    orientations = np.array([[(k >> i)&1 for i in range(4)] for k in range(8)])*2-1
    error = np.square(np.einsum("ti,niq->ntq", orientations, diff)).sum(2)
    direction = orientations[error.argmin(1)]
    data = ["#pragma once", "// Generated by tools/spectrum/fit.py. See the measure check in tests/native/packets.cpp.",
            "// Packet fit for CIE 1931, CIE (2019), https://doi.org/10.25039/CIE.DS.xvudnb9b",
            "// Numerical data under CC BY-SA 4.0 https://creativecommons.org/licenses/by-sa/4.0/",
            f"constexpr int PacketMinTickets={MINIMUM};",
            "SG_PACKET_TABLE unsigned packetAliases[512]={"]
    for row in cells.reshape((-1,8)):
        data.append("    " + ",".join("0x%08xu" % i for i in row) + ",")
    data.extend(["};", "SG_PACKET_TABLE PacketRule packetRules[] = {"])
    for a, b in zip(intervals*direction, .25/w):
        base = ",".join("%.1ff"%v for v in a)
        pdf = ",".join("%.9ef"%v for v in b)
        data.append("    {{" + base + "},{" + pdf + "}},")
    data.append("};")
    content = "\n".join(data)+"\n"
    output.write_text(content, encoding="ascii", newline="\n")
    print(f"{len(w)} rules, interval mass error {np.max(np.abs(recovered-1)):.2e}, {output}")


if __name__ == "__main__":
    write(Path(__file__).resolve().parents[2]/"native"/"packet_tables.cuh", *fit())
