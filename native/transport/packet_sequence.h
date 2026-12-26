#pragma once
#include "detector.h"
#include "../packet_order.cuh"

// The alias sampler owns 2^22 equiprobable tickets. Adjacent table
// entries refer to groups with complementary mean colour errors. A
// complete block of 4096 passes visits every group, one ticket per pass.
namespace detector {
SG unsigned groupedWord(unsigned word) {
    const unsigned group=packetOrder[word>>12];
    return (group<<10)|((word&3u)<<22)|((word>>2)&1023u);
}

SG unsigned packetBits(const Sampler& samples) {
    const unsigned pass=samples.i;
    const unsigned key=hash32(samples.key ^ ((pass>>12)*0x8e2e477du) ^ 0x498ad2c5u);
    // Scramble the high digits first. Thus an aligned run of 2,4,...,4096
    // draws maps to an intact group of that size. Vary the remaining
    // digits for the hero and within-group ticket. At fixed pass, both
    // the key scramble and the final 24-bit permutation preserve uniformity.
    const unsigned address=(pass<<20)|(hash32(pass+0x4ea7u)>>12);
    return groupedWord(scramble(reverse(address),key)>>8);
}
} // namespace detector
