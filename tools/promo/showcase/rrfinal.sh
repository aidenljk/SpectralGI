#!/bin/bash
# Final DLSS RR of the parts of a split shot that rendered on THIS host: waits for each part's DONE, moves their AOV
# dumps into one folder and denoises frames first..first+count-1 as one sequence (one RR history across the part
# boundaries) to $SGI/exr/<shot>/ + FINAL. Parts rendered on other hosts keep their live frames (rrlive.sh): the link
# between rented hosts (~1 Mbit/s) is far too slow for 250 MB dumps.
# Usage: rrfinal.sh <shot> <first> <count> <part dir under $SGI/out>...
shot=$1; first=$2; count=$3; shift 3; SGI=${SGI:-/opt/sgi}
jar=${SGI_JAR:-$SGI/src/spectralgi-0.5.0.jar}
[ -f "$jar" ] || { echo "Missing SpectralGI jar: $jar" >&2; exit 1; }
for p in "$@"; do while [ ! -f "$SGI/out/$p/DONE" ]; do sleep 300; done; done
dst=$SGI/out/$shot/spectralgi/renders/$shot; mkdir -p "$dst"
for p in "$@"; do find "$SGI/out/$p" -name 'frame-*.aov' -size +0 -exec mv -t "$dst" {} +; done
o=$SGI/exr/$shot; mkdir -p "$o" "$SGI/rrlive-tmp"; rm -f "$o/FINAL"
export LD_LIBRARY_PATH=$SGI/native${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH} CUDA_VISIBLE_DEVICES=${GPU:-0}
$SGI/jdk/bin/java -Xss16m --enable-native-access=ALL-UNNAMED -Dspectralgi.nativeDir=$SGI/native -Dquality=5 -Dfps=24 \
    -Dfollow=true -Dpatience=1 -Dpng=false -Dexr="$o" -cp "$jar" \
    "$SGI/src/tools/promo/RrDenoise.java" "$dst" "$SGI/rrlive-tmp" 1.0 $first $count >> "$o/final-$first.log" 2>&1
n=$(find "$o" -name 'frame-*.exr' | wc -l)
[ "$n" -ge "$count" ] && touch "$o/FINAL"
echo "${shot^^} FINAL $first+$count: $n frames $(date +%T)" >> "$SGI/out/queue.log"
