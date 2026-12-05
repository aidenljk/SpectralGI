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
import urllib.request
import zipfile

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


# Jar resources. pathtrace.ptx is the output of builds before the OptiX IR: removed, or it would be packed into the jar.
OUTPUTS={"pathtrace.cu":"pathtrace.optixir","nrc.cu":"nrc.ptx","post.cu":"post.ptx","offline.cu":"offline.ptx"}


def compile_device(sdk,all_ptx=False):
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
        for source,optix,ir in (("pathtrace.cu",True,not all_ptx),("nrc.cu",False,False),("post.cu",False,False),
                                ("offline.cu",True,False)):
            p=ctypes.c_void_p()
            code=PROJECT/"native"/source
            checked(api.nvrtcCreateProgram(ctypes.byref(p),code.read_bytes(),source.encode(),0,None,None))
            try:
                opts=["--std=c++17","--gpu-architecture=compute_75","--use_fast_math",
                      *(["--device-as-default-execution-space"] if optix else []),*(["--optix-ir"] if ir else []),
                      "-I"+str(PROJECT/"native"),"-I"+str(sdk/"optix"/"include"),"-I"+str(sdk/"cuda"/"include")]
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
                output=resources/OUTPUTS[source]
                output.write_bytes(data)
                print(f"Compiled {output} ({len(data):,} bytes{', PTX' if all_ptx and source=='pathtrace.cu' else ''})")
            finally:
                api.nvrtcDestroyProgram(ctypes.byref(p))


if __name__=="__main__":
    arg=argparse.ArgumentParser()
    arg.add_argument("--sdk",type=Path,default=sgienv.deps()/"sdk")
    arg.add_argument("--prepare",action="store_true")
    arg.add_argument("--ptx",action="store_true",help="pathtrace.cu as PTX too, under the same name (measurements)")
    args=arg.parse_args()
    cache=args.sdk.resolve()
    prepare(cache)
    if not args.prepare: compile_device(cache,args.ptx)
