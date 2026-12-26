#!/bin/bash
# Raw AOV frames of a showcase shot -> DLSS Ray Reconstruction (DLAA) -> H.264 (crf 12 4:2:0 + crf 4 4:4:4 master)
# and half-float OpenEXR frames for grading ($SGI/exr/<shot>/, marked complete by a FINAL file; linear, exposed);
# the AOV dumps are deleted once both videos exist. Usage: encode-shot.sh <shot> <work dir> [width] [height]
set -u
shot=$1; out=$2; w=${3:-2560}; h=${4:-1440}; fps=24
SGI=${SGI:-/opt/sgi}
jar=${SGI_JAR:-$SGI/src/spectralgi-0.5.0.jar}
[ -f "$jar" ] || { echo "Missing SpectralGI jar: $jar" >&2; exit 1; }
export LD_LIBRARY_PATH=$SGI/native${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}     # OIDN core / device libraries
java="$SGI/jdk/bin/java -Xss16m --enable-native-access=ALL-UNNAMED -Dspectralgi.nativeDir=$SGI/native"
cd "$out"
log=$out/render.log
dir=spectralgi/renders/$shot
frames=$(ls "$dir"/frame-*.aov 2>/dev/null | wc -l)
exr=$SGI/exr/$shot; rm -f "$exr/FINAL"
$java -Dquality=5 -Dfps=$fps -Dexr="$exr" -cp "$jar" "$SGI/src/tools/promo/RrDenoise.java" "$dir" rr 1.0 2>&1 |
    grep -E 'RrDenoise|Exception|Error' >> "$log"
n=$(ls rr/frame-*.png 2>/dev/null | wc -l)
[ "$(ls "$exr"/frame-*.exr 2>/dev/null | wc -l)" -ge "$frames" ] && [ "$frames" -gt 0 ] && touch "$exr/FINAL"
if [ "$n" -ge "$frames" ] && [ "$n" -gt 0 ]; then
    "$SGI/ffmpeg" -y -loglevel error -framerate $fps -i rr/frame-%05d.png -c:v libx264 -preset slow -crf 12 -pix_fmt yuv420p \
        "$out/$shot-${w}x$h.mp4" >> "$log" 2>&1
    "$SGI/ffmpeg" -y -loglevel error -framerate $fps -i rr/frame-%05d.png -c:v libx264 -preset slow -crf 4 -pix_fmt yuv444p \
        "$out/$shot-${w}x$h-master.mp4" >> "$log" 2>&1
    [ -s "$out/$shot-${w}x$h-master.mp4" ] && rm -f "$dir"/frame-*.aov "$dir"/frame-*.exr
    echo "=== done $(date +%T): $n frames, $(ls "$out"/*.mp4 | wc -l) videos" >> "$log"
else
    echo "=== RR produced $n of $frames frames: raw frames kept" >> "$log"
fi
