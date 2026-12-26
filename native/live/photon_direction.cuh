#pragma once
// Weighted sampling without replacement, k=1. A photon of flux f
// competes with f / Exp(1). A cell stores both the sum of all fluxes
// and the maximum key. Multiplying that maximum by the reconstruction
// weight lets the next race merge neighbouring cells exactly.
namespace directional {
using Key=unsigned long long;
SG unsigned encode(V d) {
    V v=d*(1.f/(fabsf(d.x)+fabsf(d.y)+fabsf(d.z)));
    float x=v.x,y=v.y;
    if(v.z<0.f) {
        x=copysignf(1.f-fabsf(v.y),v.x);
        y=copysignf(1.f-fabsf(v.x),v.y);
    }
    const unsigned a=unsigned(sat(.5f*x+.5f)*65535.f+.5f);
    const unsigned b=unsigned(sat(.5f*y+.5f)*65535.f+.5f);
    return a|(b<<16);
}
SG V decode(unsigned code) {
    const float x=(code&65535u)*(2.f/65535.f)-1.f;
    const float y=(code>>16)*(2.f/65535.f)-1.f;
    const float z=1.f-fabsf(x)-fabsf(y);
    return unit(z<0.f?vec(copysignf(1.f-fabsf(y),x),copysignf(1.f-fabsf(x),y),z):vec(x,y,z));
}
SG float draw(unsigned seed,unsigned cell) {
    // Distinct hashes are essential when the same photon splats to
    // four cells. Use an open interval to avoid infinities.
    const float u=(float(hash32(seed^hash32(cell))>>9)+.5f)*(1.f/8388608.f);
    return -1.f/logf(u);
}
SG Key pack(float priority,unsigned code) {
    return priority>0.f?(Key(__float_as_uint(priority))<<32)|code:0;
}
SG Key rescale(Key sample,float weight) {
    return pack(__uint_as_float(unsigned(sample>>32))*weight,unsigned(sample));
}
SG Key best(Key a,Key b) { return a>b?a:b; }
} // namespace directional
