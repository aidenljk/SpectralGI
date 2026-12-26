#pragma once
#include "../optics.cuh"

// The two unscattered camera branches already contain the full Beer
// factor. Condition their companion on at least one collision before
// the same finite surface. A homogeneous RGB flight H competes with
// an independent heterogeneous flight F (height fog, mist or bubbles).
namespace firstCollision {
struct Flight {
    float probability;  // total collision probability, applied once
    float distance;     // length means the homogeneous flight missed
    float fogChance;    // one for a free race, P(F < length) on an H miss
};
SG Flight conditional(V pick,V sigma,float length,float opticalDepth,float choice,float u) {
    const V p=vec(-expm1f(-sigma.x*length),-expm1f(-sigma.y*length),-expm1f(-sigma.z*length));
    const V mass=pick*p;
    const float h=sat(mass.x+mass.y+mass.z),f=-expm1f(-opticalDepth);
    const float total=h+(1.f-h)*f;
    // P(H hits) + P(H misses) P(F hits). In the first case F can
    // win only before H and is sampled without truncation in optical
    // depth. In the second case it must hit. The winner has exactly
    // its ordinary density divided by total, including all RGB lanes.
    const float t=choice*total;
    if(!(t<h)) return {total,length,f};
    const int k=t<mass.x?0:t<mass.x+mass.y?1:2;
    const float rate=component(sigma,k);
    float d=-log1pf(-u*component(p,k))/rate;
    // In a very thin interval the last uniform can round to the far
    // endpoint. This branch was sampled with support [0,length).
    if(!(d<length)) d=__uint_as_float(__float_as_uint(length)-1u);
    return {total,d,1.f};
}
}