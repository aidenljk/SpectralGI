"""Build the mod: device code (OptiX IR, PTX), the native renderer DLL, the bundled runtime libraries and the jar.

Run: python tools/build.py [--deploy] [--ngx] [--skip-device] [--skip-native]
  --deploy       also copy the jar into the development instance's mods folder
  --ngx          force a DLSS bridge rebuild using the portable MSVC
Every step stops the build when it fails: a failed native build must never leave the previous DLL in the jar
unnoticed. Locations come from local.properties (see sgienv.py and local.properties.example).
"""
import argparse
import subprocess
import sys
import time

import sgienv

TOOLS = sgienv.REPO / "tools"
RUNTIME = ("spectralgi.dll", "pathtrace.sgm", "nrc.ptx", "post.ptx", "offline.sgm", "embree4.dll", "tbb12.dll",
           "OpenImageDenoise.dll", "OpenImageDenoise_core.dll", "OpenImageDenoise_device_cpu.dll",
           "OpenImageDenoise_device_cuda.dll", "ngxbridge.dll", "nvngx_dlssd.dll")


def step(name, command):
    print(f"== {name}", flush=True)
    start = time.time()
    result = subprocess.run(command)
    if result.returncode:
        sys.exit(f"{name} failed with exit code {result.returncode}")
    print(f"== {name}: {time.time() - start:.1f} s", flush=True)


def powershell(script, *arguments):
    return ["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", str(TOOLS / script), *arguments]


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--deploy", action="store_true")
    p.add_argument("--ngx", action="store_true")
    device = p.add_mutually_exclusive_group()
    device.add_argument("--skip-device", action="store_true")
    device.add_argument("--rebuild-device", action="store_true", help="recompile every device module")
    p.add_argument("--skip-native", action="store_true")
    args = p.parse_args()
    if not args.skip_device:
        step("device code (NVRTC)", [sys.executable, str(TOOLS / "build-device.py"),
                                     *(["--rebuild"] if args.rebuild_device else [])])
    if not args.skip_native:
        step("native renderer (MinGW-w64)", powershell("build-native.ps1"))
    resources = sgienv.NATIVE_RESOURCES
    if not all((resources / name).is_file() for name in ("embree4.dll", "OpenImageDenoise.dll", "tbb12.dll")):
        step("runtime libraries", [sys.executable, str(TOOLS / "fetch-libs.py")])
    bridge = resources / "ngxbridge.dll"
    inputs = (sgienv.REPO / "native/ngxbridge.cpp", sgienv.REPO / "native/ngx_inputs.h",
              TOOLS / "build-ngxbridge.ps1")
    # A normal native build must not pair the new session ABI with the
    # former global bridge. --skip-native retains a matched binary pair.
    if (args.ngx or not bridge.is_file() or not args.skip_native and
            (any(source.stat().st_mtime_ns > bridge.stat().st_mtime_ns for source in inputs)
             or b"ngxb_query" not in bridge.read_bytes())):
        step("DLSS bridge (MSVC)", powershell("build-ngxbridge.ps1"))
    missing = [name for name in RUNTIME if not (resources / name).is_file()]
    if missing:
        sys.exit("native resources missing: " + ", ".join(missing))
    step("mod jar", [sys.executable, str(TOOLS / "build-java.py"), *(["--deploy"] if args.deploy else [])])


if __name__ == "__main__":
    main()
