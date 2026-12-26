#pragma once
#include "../optics.cuh"

// Balance heroes across distinct paths of one pixel in one iteration.
// The decision to take k samples has already been made. Do not carry
// a stratum into a later (potentially adaptive) iteration, or replace
// packets pinned by photon merging. Only the two high bits choose the
// hero in balancedPacket and weightedPacket. XOR with a fixed mask is
// a bijection for every sample, even in an incomplete group of four.
namespace heroStrata {
SG unsigned group(unsigned job,unsigned it,unsigned pixel,unsigned j) {
    return hash32(hash32(job^0x78918437u)+hash32(it^0xe231bc51u)+
                  pixel*0xd3a2646du+(j>>2)*0x3c6ef373u);
}
SG unsigned bits(unsigned common,unsigned path,unsigned j) {
    const unsigned lane=((j&1u)<<1)|((j&2u)>>1); // opposite, then adjacent
    return (((common>>30)^lane)<<22) | ((path>>8)&0x3fffffu);
}
SG float sample(unsigned common,unsigned path,unsigned j) {
    return bits(common,path,j)*(1.f/16777216.f);
}
}
