#!/bin/bash
# Linux version of render-shot.ps1 (rented GPUs): one showcase shot -> raw frames (resumable) -> DLSS Ray
# Reconstruction (DLAA) -> H.264, then the bulky per-frame files are deleted (an AOV dump is ~250 MB at 1440p).
# Usage: render-shot.sh <shot> <seconds per frame> [frames] [width] [height]
# Environment: SGI (default /opt/sgi: jdk/, native/, src/ (jar, tools), scenes/showcase/<shot>/), GPU via CUDA_VISIBLE_DEVICES.
#   FIRST=<n> and [frames] define a zero-based half-open interval.
#   RENDER_ONLY=1 stops after AOVs. OUT=<dir> overrides the work folder.
set -u -o pipefail
shot=$1; sec=$2; maxFrames=${3:-0}; w=${4:-2560}; h=${5:-1440}; fps=24
SGI=${SGI:-/opt/sgi}
export LD_LIBRARY_PATH=$SGI/native${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}     # OIDN core / device libraries
# -Xss16m: NGX initialisation overflows the JVM's default 1 MB thread stack on Linux
java=("$SGI/jdk/bin/java" -Xss16m --enable-native-access=ALL-UNNAMED "-Dspectralgi.nativeDir=$SGI/native")
jar=${SGI_JAR:-$SGI/src/spectralgi-0.6.0.jar}
[ -f "$jar" ] || { echo "Missing SpectralGI jar: $jar" >&2; exit 1; }
promo=$SGI/src/tools/promo
rec=$SGI/scenes/showcase/$shot
out=${OUT:-$SGI/out/$shot}
first=${FIRST:-0}
mkdir -p "$out" && cd "$out" || exit 1
last=$(grep -E '^[0-9]' "$rec/track.txt" | tail -1 | cut -d' ' -f1)
total=$(python3 -c 'import math, sys; print(math.floor(float(sys.argv[1])*float(sys.argv[2])+1e-5)+1)' "$last" "$fps") || exit 1
frames=$total
[ "$maxFrames" -gt 0 ] && [ "$maxFrames" -lt "$frames" ] && frames=$maxFrames
log=$out/render.log
echo "=== $shot: frames $first..$((frames-1)) ${w}x$h, $sec s per frame, start $(date +%T)" >> "$log"
dir=spectralgi/renders/$shot
[ "$first" -ge 0 ] && [ "$first" -lt "$frames" ] || { echo "Invalid frame range $first..$frames"; exit 1; }
# Write the RR inputs directly. Never create placeholder images or delete
# unrelated masters on a background timer.
complete=0
for attempt in 1 2 3; do
    if "${java[@]}" -Dspectralgi.cinemaOutput=aov -Dspectralgi.cinemaResume=true -Dspectralgi.cinemaRr=1 \
            "-Dspectralgi.cinemaFirst=$first" -cp "$jar:$promo" \
            "$promo/PromoVideo.java" "$rec/shot.job" "$rec" "$shot" "$sec" "$w" "$h" "$fps" "$frames" 2>&1 |
            grep -E 'PROMO VIDEO|Exception|Error' >> "$log"; then
        complete=1
        for ((f=first; f<frames; ++f)); do
            printf -v path '%s/frame-%05d.aov' "$dir" "$f"
            if [ ! -s "$path" ]; then complete=0; break; fi
        done
    fi
    echo "=== attempt $attempt: complete=$complete $(date +%T)" >> "$log"
    [ "$complete" = 1 ] && break
done
[ "$complete" = 1 ] || { echo "Incomplete movie. Check $log"; exit 1; }
[ "${RENDER_ONLY:-0}" = 1 ] && { echo "=== render only: done $(date +%T)" >> "$log"; exit 0; }
"$SGI/encode-shot.sh" "$shot" "$out" "$w" "$h"
