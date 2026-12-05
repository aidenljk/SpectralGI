"""Fetch the third-party runtime libraries the mod bundles and stage them in the native resources.

Run: python tools/fetch-libs.py
Downloads the pinned Intel Embree and Open Image Denoise release archives into <deps>/libs (see sgienv.py) and
copies the DLLs the renderer loads at run time into src/main/resources/native/windows-x86_64 and their license
texts into src/main/resources/native/licenses, where build-java.py packs them into the jar. Both libraries are loaded with LoadLibrary / GetProcAddress, so no
headers or import libraries are needed. NVIDIA's nvngx_dlssd.dll is staged by build-ngxbridge.ps1.
"""
import hashlib
import shutil
import subprocess
import zipfile

import sgienv

ARCHIVES = (
    ("https://github.com/RenderKit/embree/releases/download/v4.5.0/embree-4.5.0.x64.windows.zip",
     "06771c1463008e2fac2c9ae165902de302946f70b1b0fd21f91c55a4c88683f6",
     ("bin/embree4.dll",)),
    ("https://github.com/RenderKit/oidn/releases/download/v2.5.1/oidn-2.5.1.x64.windows.zip",
     "f11f91bc072a5e3a564515724cb72ab8fcfbc445c84a84c197ff9b16cc01396f",
     tuple("oidn-2.5.1.x64.windows/bin/" + name for name in (
         "OpenImageDenoise.dll", "OpenImageDenoise_core.dll", "OpenImageDenoise_device_cpu.dll",
         "OpenImageDenoise_device_cuda.dll", "tbb12.dll"))),
)


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def main():
    libs = sgienv.deps() / "libs"
    libs.mkdir(parents=True, exist_ok=True)
    sgienv.NATIVE_RESOURCES.mkdir(parents=True, exist_ok=True)
    for url, digest, members in ARCHIVES:
        archive = libs / url.rsplit("/", 1)[1]
        if not archive.is_file() or sha256(archive) != digest:
            part = archive.with_suffix(".part")
            subprocess.run(["curl.exe", "--fail", "--location", "--silent", "--show-error", "--retry", "4",
                            "--retry-all-errors", "--connect-timeout", "20", "--output", str(part), url], check=True)
            if sha256(part) != digest:
                raise RuntimeError("SHA-256 mismatch for " + archive.name)
            part.replace(archive)
        with zipfile.ZipFile(archive) as z:
            for member in members:
                target = sgienv.NATIVE_RESOURCES / member.rsplit("/", 1)[1]
                with z.open(member) as source, target.open("wb") as out:
                    shutil.copyfileobj(source, out)
                print(f"Staged {target.name} ({target.stat().st_size:,} bytes)")
            # the licence and third-party notices of the binary distribution travel with its DLLs (native/licenses/)
            notices = sgienv.NATIVE_RESOURCES.parent / "licenses" / archive.name.split("-", 1)[0]
            notices.mkdir(parents=True, exist_ok=True)
            for member in z.namelist():
                name = member.rsplit("/", 1)[1]
                if "/doc/" in "/" + member and name.endswith(".txt") and ("LICENSE" in name or "third-party" in name):
                    (notices / name).write_bytes(z.read(member))


if __name__ == "__main__":
    main()
