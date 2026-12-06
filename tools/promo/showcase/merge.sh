#!/bin/bash
# One shot rendered in parts (render-shot.sh with FIRST / a frame count, RENDER_ONLY=1, OUT=$SGI/out/<part>; parts from
# other hosts rsynced flat into $SGI/out/<part>/ and marked with a DONE file): waits for every part's DONE, moves the raw
# frames into $SGI/out/<shot>, then RR + encode (encode-shot.sh). Usage: merge.sh <shot> <part>...
shot=$1; shift; SGI=${SGI:-/opt/sgi}; cd $SGI
for p in "$@"; do while [ ! -f out/$p/DONE ]; do sleep 300; done; done
dst=out/$shot/spectralgi/renders/$shot; mkdir -p $dst
for p in "$@"; do mv out/$p/frame-*.aov out/$p/spectralgi/renders/$shot/frame-*.aov $dst/ 2>/dev/null; done
CUDA_VISIBLE_DEVICES=${CUDA_VISIBLE_DEVICES:-0} ./encode-shot.sh $shot $SGI/out/$shot
echo "${shot^^} DONE $(date +%T)" >> out/queue.log
