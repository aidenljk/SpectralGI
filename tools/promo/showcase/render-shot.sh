#!/bin/bash
# Linux version of render-shot.ps1 (rented GPUs): one showcase shot -> raw frames (resumable) -> DLSS Ray
# Reconstruction (DLAA) -> H.264, then the bulky per-frame files are deleted (an AOV dump is ~250 MB at 1440p).
# Usage: render-shot.sh <shot> <seconds per frame> [frames] [width] [height]
# Environment: SGI (default /opt/sgi: jdk/, native/, src/ (jar, tools), scenes/showcase/<shot>/), GPU via CUDA_VISIBLE_DEVICES.
#   FIRST=<n>  render only frames n.. (empty placeholder .aov files stand in for 0..n-1, so the resume logic skips them;
#              for splitting one shot over two GPUs); RENDER_ONLY=1 stops after the raw frames; OUT=<dir> overrides
#              the work folder ($SGI/out/<shot>).
set -u
shot=$1; sec=$2; maxFrames=${3:-0}; w=${4:-2560}; h=${5:-1440}; fps=24
SGI=${SGI:-/opt/sgi}
export LD_LIBRARY_PATH=$SGI/native${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}     # OIDN core / device libraries
# -Xss16m: NGX initialisation overflows the JVM's default 1 MB thread stack on Linux
java="$SGI/jdk/bin/java -Xss16m --enable-native-access=ALL-UNNAMED -Dspectralgi.nativeDir=$SGI/native"
jar=${SGI_JAR:-$SGI/src/spectralgi-0.2.0.jar}
[ -f "$jar" ] || { echo "Missing SpectralGI jar: $jar" >&2; exit 1; }
promo=$SGI/src/tools/promo
rec=$SGI/scenes/showcase/$shot
out=${OUT:-$SGI/out/$shot}
first=${FIRST:-0}
mkdir -p "$out" && cd "$out"
last=$(grep -E '^[0-9]' "$rec/track.txt" | tail -1 | cut -d' ' -f1)
frames=$(python3 -c "import math; print(int(math.floor($last*$fps))+1)")
[ "$maxFrames" -gt 0 ] && [ "$maxFrames" -lt "$frames" ] && frames=$maxFrames
log=$out/render.log
echo "=== $shot: frames $first..$((frames-1)) ${w}x$h, $sec s per frame, start $(date +%T)" >> "$log"
dir=spectralgi/renders/$shot
mkdir -p "$dir"
for ((f = 0; f < first; ++f)); do p=$(printf "%s/frame-%05d.aov" "$dir" $f); [ -e "$p" ] || : > "$p"; done
# raw EXR / PNG previews are not needed (RR reads the AOV dumps): delete them as they appear to save disk
( while sleep 120; do rm -f "$dir"/frame-*.exr; done ) & cleaner=$!
for attempt in 1 2 3; do
    $java -Dspectralgi.cinemaAov=true -Dspectralgi.cinemaResume=true -Dspectralgi.cinemaRr=1 -cp "$jar:$promo" \
        "$promo/PromoVideo.java" "$rec/shot.job" "$rec" "$shot" "$sec" "$w" "$h" "$fps" "$frames" 2>&1 |
        grep -E 'PROMO VIDEO|Exception|Error' >> "$log"
    done=$(ls "$dir"/frame-*.aov 2>/dev/null | wc -l)
    echo "=== attempt $attempt: $done frames $(date +%T)" >> "$log"
    [ "$done" -ge "$frames" ] && break
done
kill $cleaner 2>/dev/null; rm -f "$dir"/frame-*.exr
if [ "$first" -gt 0 ]; then find "$dir" -name 'frame-*.aov' -size 0 -delete; fi
[ "${RENDER_ONLY:-0}" = 1 ] && { echo "=== render only: done $(date +%T)" >> "$log"; exit 0; }
"$SGI/encode-shot.sh" "$shot" "$out" "$w" "$h"
