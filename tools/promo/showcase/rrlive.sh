#!/bin/bash
# Live DLSS RR of one render part while it renders: frames first..first+count-1 of <aov dir> are denoised in order as
# their .aov dumps complete (RrDenoise -Dfollow) and written as half-float OpenEXR to $SGI/exr-live/<shot>/, for
# downloading frame by frame. A split shot's parts each start a fresh RR history; encode-shot.sh's full-sequence pass
# ($SGI/exr/<shot>/, FINAL) replaces these frames. Usage: rrlive.sh <shot> <aov dir> <first> <count> [gpu]
shot=$1; dir=$2; first=$3; count=$4; SGI=${SGI:-/opt/sgi}
jar=${SGI_JAR:-$SGI/src/spectralgi-0.5.0.jar}
[ -f "$jar" ] || { echo "Missing SpectralGI jar: $jar" >&2; exit 1; }
export LD_LIBRARY_PATH=$SGI/native${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH} CUDA_VISIBLE_DEVICES=${5:-0}
o=$SGI/exr-live/$shot; mkdir -p "$o" "$SGI/rrlive-tmp"
$SGI/jdk/bin/java -Xss16m --enable-native-access=ALL-UNNAMED -Dspectralgi.nativeDir=$SGI/native -Dquality=5 -Dfps=24 \
    -Dfollow=true -Dpatience=${PATIENCE:-36} -Dpng=false -Dexr="$o" -cp "$jar" \
    "$SGI/src/tools/promo/RrDenoise.java" "$dir" "$SGI/rrlive-tmp" 1.0 $first $count >> "$o/live-$first.log" 2>&1
