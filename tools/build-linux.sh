#!/bin/sh
# Headless Linux build of the native renderer (offline / cinema rendering on rented GPUs; no game, no GL interop).
# The device code (PTX / OptiX IR) is the jar's, built on Windows; this builds only the host libraries:
#   libspectralgi.so (JNI + renderer + CPU workers; Win32 calls mapped by native/platform.h)
#   libngxbridge.so  (DLSS Ray Reconstruction through the NGX CUDA API; needs the Linux DLSS SDK)
# Usage: tools/build-linux.sh <out dir> <optix include dir> <jdk dir> [dlss sdk dir]
# Run with -Dspectralgi.nativeDir=<out dir>; the DLSS feature library (libnvidia-ngx-dlssd.so.*) goes into <out dir>.
set -e
repo=$(cd "$(dirname "$0")/.." && pwd)
out=$1; optix=$2; jdk=$3; dlss=$4
cuda=${CUDA_HOME:-/usr/local/cuda}
mkdir -p "$out"
g++ -std=c++17 -O2 -DNDEBUG -fPIC -shared -w \
    -I"$optix" -I"$cuda/include" -I"$jdk/include" -I"$jdk/include/linux" -idirafter "$repo/native/linux" \
    "$repo/native/host.cpp" "$repo/native/renderer.cpp" "$repo/native/optix_programs.cpp" "$repo/native/geometry.cpp" "$repo/native/emitter_table.cpp" "$repo/native/geometry_build.cpp" "$repo/native/water_geometry.cpp" "$repo/native/atmosphere.cpp" "$repo/native/realtime.cpp" "$repo/native/live_frame.cpp" "$repo/native/offline_render.cpp" "$repo/native/adaptive.cpp" "$repo/native/adaptive_budget.cpp" "$repo/native/offline.cpp" \
    -L"$cuda/lib64/stubs" -lcuda -ldl -lpthread -Wl,--no-undefined -o "$out/libspectralgi.so"
echo "built $out/libspectralgi.so"
if [ -n "$dlss" ]; then
    g++ -std=c++17 -O2 -fPIC -shared -w -I"$dlss/include" -I"$cuda/include" "$repo/native/ngxbridge.cpp" \
        "$dlss/lib/Linux_x86_64/libnvsdk_ngx.a" -L"$cuda/lib64/stubs" -lcuda -ldl -lpthread -o "$out/libngxbridge.so"
    cp "$dlss"/lib/Linux_x86_64/rel/libnvidia-ngx-dlssd.so.* "$out/"
    echo "built $out/libngxbridge.so"
fi
