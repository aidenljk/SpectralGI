"""Fetch build-only SDK headers/NVRTC, then compile the device code (OptiX IR for the OptiX programs, PTX for the CUDA kernels).

Run: python tools/build-device.py [--sdk <cache-directory>]     (default: <deps>/sdk, see sgienv.py)
The released mod only needs the NVIDIA display driver. No NVRTC DLL is bundled.
"""
import argparse
import concurrent.futures
import ctypes
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import struct
import time
import urllib.request
import zipfile

import device_cache
import sgienv

PROJECT = Path(__file__).resolve().parents[1]


def download(url, path, sha256=None):
    path.parent.mkdir(parents=True, exist_ok=True)
    if path.exists() and sha256 and hashlib.sha256(path.read_bytes()).hexdigest() != sha256:
        path.unlink()
    if not path.exists():
        temp = path.with_suffix(path.suffix + ".part")
        subprocess.run(["curl.exe","--fail","--location","--silent","--show-error",
                        "--retry","4","--retry-all-errors","--connect-timeout","20",
                        "--output",str(temp),url],check=True)
        if sha256 and hashlib.sha256(temp.read_bytes()).hexdigest() != sha256:
            raise RuntimeError(f"Incomplete download for {path.name}")
        temp.replace(path)
    if sha256 and hashlib.sha256(path.read_bytes()).hexdigest() != sha256:
        raise RuntimeError(f"SHA-256 mismatch for {path.name}")
    return path


def cuda_package(name, version, sdk):
    index = f"https://pypi.org/pypi/{name}/{version}/json"
    with urllib.request.urlopen(index, timeout=40) as response:
        metadata = json.load(response)
    wheel = next(f for f in metadata["urls"] if "win_amd64" in f["filename"])
    src = download(wheel["url"], sdk / "downloads" / wheel["filename"], wheel["digests"]["sha256"])
    with zipfile.ZipFile(src) as archive:
        for info in archive.infolist():
            parts = Path(info.filename).parts
            if info.is_dir() or len(parts)<4 or parts[0]!="nvidia" or parts[2] not in ("bin","include","lib"):
                continue
            path = sdk / "cuda" / Path(*parts[2:])
            path.parent.mkdir(parents=True, exist_ok=True)
            with archive.open(info) as data, path.open("wb") as output:
                shutil.copyfileobj(data, output)


def optix_headers(sdk):
    z = download("https://codeload.github.com/NVIDIA/optix-dev/zip/refs/tags/v8.1.0",
                 sdk/"downloads"/"optix-dev-8.1.0.zip",
                 "527d3612881471024c257f6d5be293dbe6c633e33ef8e76f1de499eb916e82b9")
    with zipfile.ZipFile(z) as archive:
        for info in archive.infolist():
            parts = Path(info.filename).parts[1:]
            if info.is_dir() or not parts or parts[0]!="include":
                continue
            dest = sdk/"optix"/Path(*parts)
            dest.parent.mkdir(parents=True, exist_ok=True)
            dest.write_bytes(archive.read(info))


def prepare(sdk):
    if (sdk/"ready-12.9-8.1").exists():
        return
    with concurrent.futures.ThreadPoolExecutor() as pool:
        jobs = [pool.submit(optix_headers, sdk)]
        for name, version in (("nvidia-cuda-runtime-cu12","12.9.79"),
                              ("nvidia-cuda-nvcc-cu12","12.9.86"),
                              ("nvidia-cuda-nvrtc-cu12","12.9.86")):
            jobs.append(pool.submit(cuda_package, name, version, sdk))
        for j in jobs:
            j.result()
    (sdk/"ready-12.9-8.1").touch()


# Fixed order of the independently loadable OptiX modules, mirrored by Renderer::Family.
FAMILIES = ("CORE", "BDPT", "VCM", "SPPM", "MLT", "ADAPTIVE", "RECONNECT", "QUERIES", "MANIFOLD", "FILM",
            "CAMERA_TILES", "CAMERA_RECONNECT")

# Jar resources. pathtrace.ptx is the output of builds before the OptiX IR: removed, or it would be packed into the jar.
OUTPUTS={"pathtrace.cu":"pathtrace.sgm","nrc.cu":"nrc.ptx","post.cu":"post.ptx","offline.cu":"offline.sgm"}


def compile_device(sdk,all_ptx=False,workers=3,monolithic=False,rebuild=False,audit=None,audit_path=None):
    sources = [*OUTPUTS, "sky_solver.cu", "spectral_live.cu", "queries.cu", "camera.cu"]
    def snapshot():
        return {source: device_cache.inputs(PROJECT / "native", source) for source in sources}

    deps = snapshot()
    sdk_id = device_cache.toolchain(sdk)
    cache = PROJECT / "build" / "nvrtc"
    compiled = []
    hits = []
    bin_dir=sdk/"cuda"/"bin"
    os.environ["PATH"]=str(bin_dir)+os.pathsep+os.environ.get("PATH","")
    with os.add_dll_directory(str(bin_dir)):
        builtins=ctypes.CDLL(str(bin_dir/"nvrtc-builtins64_129.dll"))
        api=ctypes.CDLL(str(bin_dir/"nvrtc64_120_0.dll"))
        def checked(result):
            if result: raise RuntimeError(f"NVRTC error {result}")
        # pathtrace.cu: the real-time OptiX programs, compiled to OptiX IR. offline.cu: the offline OptiX programs, PTX
        # (as OptiX IR its programs need far more registers: 12x slower at the default limit, 3x at 255; devlog
        # 2026-12-05). nrc.cu, post.cu: plain CUDA kernels. PTX is compute_75: the driver compiles it for every RTX
        # GPU (Turing and newer). Both forms go through optixModuleCreate, which tells them apart.
        resources=PROJECT/"src/main/resources/native/windows-x86_64"
        resources.mkdir(parents=True,exist_ok=True)
        (resources/"pathtrace.ptx").unlink(missing_ok=True)
        def compile_one(source, family=None, fixed=False):
            start = time.monotonic()
            optix = source in ("pathtrace.cu", "offline.cu", "camera.cu", "queries.cu", "spectral_live.cu")
            ir = source == "pathtrace.cu" and not all_ptx
            opts=["--std=c++17","--gpu-architecture=compute_75","--use_fast_math",
                  *(["--device-as-default-execution-space"] if optix else []),*(["--optix-ir"] if ir else []),
                  "-I"+str(PROJECT/"native"),"-I"+str(sdk/"optix"/"include"),"-I"+str(sdk/"cuda"/"include")]
            if fixed:
                opts.append("-DSG_FIXED_WALK")
            if audit_path is not None and family in ("CORE","ADAPTIVE","RECONNECT","FILM","VCM","CAMERA_TILES","CAMERA_RECONNECT"):
                opts.append(f"-DSG_AUDIT_PATH={audit_path}")
            if audit is not None and source == "pathtrace.cu" and family is None:
                opts.append(f"-DSG_AUDIT_LIVE={audit[0]}")
                if len(audit)>1:
                    opts.extend(f"-DSG_AUDIT_{axis}={value}" for axis,value in zip(("X","Y","W","H"),audit[1:]))
            if family:
                # In the split build each module leaves some shared inline helpers unused.
                opts.extend(("-DSG_SPLIT", "-DSG_" + family, "--diag-suppress=177"))
                if family == "CAMERA_RECONNECT":
                    opts.append("-DSG_RECONNECT")
            signature = device_cache.key(source, opts, deps[source], sdk_id)
            slot = cache / f"{source}-{family or 'all'}-{'fixed' if fixed else 'full'}.bin"
            if not rebuild:
                cached = device_cache.read(slot, signature)
                if cached is not None:
                    hits.append(slot)
                    return cached
            p=ctypes.c_void_p()
            code=PROJECT/"native"/source
            checked(api.nvrtcCreateProgram(ctypes.byref(p),code.read_bytes(),source.encode(),0,None,None))
            try:
                args=(ctypes.c_char_p * len(opts))(*[str.encode(s) for s in opts])
                result=api.nvrtcCompileProgram(p,len(opts),args)
                size=ctypes.c_size_t()
                checked(api.nvrtcGetProgramLogSize(p,ctypes.byref(size)))
                log=ctypes.create_string_buffer(size.value)
                checked(api.nvrtcGetProgramLog(p,log))
                if log.value: print(log.value.decode(errors="replace"),flush=True)
                checked(result)
                if ir:
                    checked(api.nvrtcGetOptiXIRSize(p,ctypes.byref(size)))
                    if not size.value: raise RuntimeError(f"NVRTC produced no OptiX IR for {source}")
                    binary=ctypes.create_string_buffer(size.value)
                    checked(api.nvrtcGetOptiXIR(p,binary))
                    data=binary.raw
                else:
                    checked(api.nvrtcGetPTXSize(p,ctypes.byref(size)))
                    text=ctypes.create_string_buffer(size.value)
                    checked(api.nvrtcGetPTX(p,text))
                    data=text.value
                print(f"Compiled {source} {family or ''}{' fixed' if fixed else ''} ({len(data):,} bytes in {time.monotonic()-start:.1f}s)", flush=True)
                compiled.append((slot, signature, data))
                return data
            finally:
                api.nvrtcDestroyProgram(ctypes.byref(p))

        # A sky or post pack never pays for an interpreter at every scattering event. The
        # programmable walkers are compiled by NVRTC here, but linked by the driver only on use.
        def archive(parts):
            return b"SGM1" + struct.pack("<I", len(parts)) + b"".join(
                struct.pack("<I", len(code)) + code for code in parts)
        with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as pool:
            # Plain CUDA sources compile quickly and reject unqualified
            # host functions that the OptiX builds allow. Check them
            # before queueing all integrator specializations.
            solver = pool.submit(compile_one, "sky_solver.cu")
            other = {name: pool.submit(compile_one, name) for name in ("post.cu", "nrc.cu")}
            outputs = {name: task.result() for name, task in other.items()}
            solver.result()
            families = (None,) if monolithic else ("MLT","RECONNECT","VCM","ADAPTIVE","BDPT","CAMERA_RECONNECT",
                                                    "MANIFOLD","SPPM","CAMERA_TILES","CORE","QUERIES","FILM")
            def source_for(family):
                if family in (None, "QUERIES"):
                    return "queries.cu"
                if family in ("CORE", "MANIFOLD", "FILM"):
                    return "camera.cu"
                return "offline.cu"

            pts = {(f, fixed): pool.submit(compile_one, source_for(f), f, fixed)
                   for f in families for fixed in (True, False)}
            live = [pool.submit(compile_one, source, None, fixed)
                    for source in ("pathtrace.cu", "spectral_live.cu") for fixed in (True, False)]
            # A plain CUDA solver shared by the game and the offline renderer. Put it in
            # the live archive so a headless renderer can rebuild a captured sky too.
            live.append(solver)
            live.append(pool.submit(compile_one, "pathtrace.cu", "PREPARE", True))
            # Spectral transport has its own walk. One programmable camera
            # supplies stable guides and path starts for both spectral banks.
            live.append(pool.submit(compile_one, "pathtrace.cu", "PRIMARY"))
            # Separated refracted rays use scalar transport in both banks.
            live.extend(pool.submit(compile_one, "spectral_live.cu", "TRANSMIT", fixed)
                        for fixed in (True, False))
            ready, pending = concurrent.futures.wait(
                [*live, *pts.values()], return_when=concurrent.futures.FIRST_EXCEPTION)
            for task in pending:
                task.cancel()
            for task in ready:
                task.result()
            outputs["pathtrace.cu"] = archive([task.result() for task in live])
            outputs["offline.cu"] = archive([pts[f, fixed].result() for fixed in (True, False)
                                              for f in ((None,) if monolithic else FAMILIES)])
        if snapshot() != deps:
            raise RuntimeError("Device sources changed during compilation. Run the build again.")
        for slot, signature, data in compiled:
            device_cache.write(slot, signature, data)
        print(f"NVRTC: {len(hits)} cached, {len(compiled)} compiled", flush=True)
        for source, data in outputs.items():
            device_cache.replace(resources / OUTPUTS[source], data)
        for obsolete in ("offline.ptx", "pathtrace.optixir"):
            (resources / obsolete).unlink(missing_ok=True)


if __name__=="__main__":
    arg=argparse.ArgumentParser()
    arg.add_argument("--sdk",type=Path,default=sgienv.deps()/"sdk")
    arg.add_argument("--prepare",action="store_true")
    arg.add_argument("--ptx",action="store_true",help="pathtrace.cu as PTX too, under the same name (measurements)")
    arg.add_argument("--workers",type=int,default=3,choices=range(1,9),help="parallel NVRTC programs")
    arg.add_argument("--monolithic",action="store_true",help="compile one offline module for A/B tests")
    arg.add_argument("--rebuild",action="store_true",help="bypass the NVRTC cache and refresh its contents")
    arg.add_argument("--audit-live",type=int,nargs="+",metavar="N",
                     help="RGB walk diagnostics only: minimum linear peak, optional x y width height (bottom up)")
    arg.add_argument("--audit-path",type=int,metavar="N",
                     help="camera terms and Adaptive estimates: minimum absolute linear RGB component (small jobs only)")
    args=arg.parse_args()
    if args.audit_path is not None and (args.monolithic or not 0<=args.audit_path<=1000000):
        arg.error("expected a split build and a path threshold in [0, 1000000]")
    if args.audit_live is not None:
        a=args.audit_live
        if len(a) not in (1,5) or any(not 0<=v<=1000000 for v in a) or not a[0] or (len(a)>1 and not min(a[3:])):
            arg.error("expected a positive threshold and optional nonempty film region")
    cache=args.sdk.resolve()
    prepare(cache)
    if not args.prepare: compile_device(cache,args.ptx,args.workers,args.monolithic,args.rebuild,args.audit_live,args.audit_path)
