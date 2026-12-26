#pragma once
// Conditional quadrature over four wavelengths. The table covers the entire
// [360,830] nm range. The sign marks a reversed within-interval coordinate.
struct PacketRule { float interval[4], density[4]; };
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
#define SG_PACKET_TABLE static __device__ const
#else
#define SG_PACKET_TABLE static constexpr
#endif
#include "packet_tables.cuh"
#undef SG_PACKET_TABLE

// 24 uniform bits: two for the choice of hero, nine for the alias slot,
// thirteen for its coin flip. Remap the surviving subinterval to [0,1).
// Given any packet, every lane is equally likely to be the hero. Its
// contribution after secondary termination is multiplied by four, exactly
// as in the ordinary stratified sample. In this scheme w.pdf is the
// reciprocal of 4 times the integration weight, not a marginal density.
SG Wavelengths balancedPacket(float u) {
    const unsigned bits=min(16777215u,unsigned(sat(u)*16777216.f));
    const unsigned rotation=bits>>22,slot=(bits>>13)&511u,x=bits&8191u;
    const unsigned code=packetAliases[slot],cut=code&65535u;
    const bool low=x<cut;
    const unsigned id=low?slot:code>>16;
    const float t=(float(low?x:x-cut)+.5f)/float(low?cut:8192u-cut);
    const PacketRule& rule=packetRules[id];
    Wavelengths w;
#pragma unroll
    for(int i=0;i<NW;++i) {
        const unsigned k=(rotation+i)&3;
        const float a=rule.interval[k];
        w.l[i]=fabsf(a)+(a>0.f?t:1.f-t);
        w.pdf[i]=rule.density[k];
    }
    return w;
}

// A pack can change the probability of a whole rule, never the choice
// of hero within it. The table is derived by the host after validation.
// Each rule owns one interval of integer tickets, even if many alias
// slots lead to it. Concatenate those ranks before jittering so bright,
// narrow lines can use all the available sub-nanometre resolution.
SG Wavelengths weightedPacket(float u,const F4* table) {
    const unsigned bits=min(16777215u,unsigned(sat(u)*16777216.f));
    const unsigned rotation=bits>>22,slot=(bits>>13)&511u,x=bits&8191u;
    const F4 pick=table[slot];
    const bool low=x<unsigned(pick.x);
    const unsigned id=low?slot:unsigned(pick.y);
    const float rank=float(x)+(low?pick.z:pick.w);
    const F4 mass=table[id+512];
    const float t=(rank+.5f)*mass.x;
    const PacketRule& rule=packetRules[id];
    Wavelengths w;
#pragma unroll
    for(int i=0;i<NW;++i) {
        const unsigned k=(rotation+i)&3;
        const float a=rule.interval[k],lo=fabsf(a);
        // A fine stratum can round to the next bin in float32.
        const float hi=__uint_as_float(__float_as_uint(lo+1.f)-1u);
        w.l[i]=fminf(hi,lo+(a>0.f?t:1.f-t));
        w.pdf[i]=rule.density[k]*mass.y;
    }
    return w;
}
