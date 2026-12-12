#!/bin/bash
# Final stills of showcase shots (stills/tNN.sgscene: start / middle / end of the move) through the photo path
# (Adaptive + OIDN): Linux / rented GPUs. Usage: render-stills.sh <seconds> <w> <h> <shot>...
# Output: $SGI/out/stills/<shot>-tNN.png (+ the render folders with EXRs and render.txt).
set -u
sec=$1; w=$2; h=$3; shift 3
SGI=${SGI:-/opt/sgi}
jar=${SGI_JAR:-$SGI/src/spectralgi-0.2.0.jar}
[ -f "$jar" ] || { echo "Missing SpectralGI jar: $jar" >&2; exit 1; }
export LD_LIBRARY_PATH=$SGI/native${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}     # OIDN core / device libraries
java="$SGI/jdk/bin/java -Xss16m --enable-native-access=ALL-UNNAMED -Dspectralgi.nativeDir=$SGI/native"
promo=$SGI/src/tools/promo
out=$SGI/out/stills
mkdir -p "$out" && cd "$out"
for shot in "$@"; do
    rec=$SGI/scenes/showcase/$shot
    for still in "$rec"/stills/t*.sgscene; do
        id=$shot-$(basename "$still" .sgscene)
        [ -s "$id.png" ] && continue
        $java -cp "$jar:$promo" "$promo/PromoRender.java" "$rec/shot.job" "$still" "$id" "$sec" "$w" "$h" 2>&1 |
            grep -E 'PROMO RENDER|Exception|Error' >> render.log
        cp "spectralgi/renders/$id/final.png" "$id.png" 2>/dev/null
        echo "=== $id $(date +%T) $( [ -s "$id.png" ] && echo ok || echo FAILED)" >> render.log
    done
done
