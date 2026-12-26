#pragma once

// Surface patches are tied to real quads, not screen pixels. Local coordinates
// increase along axes (normalAxis+1)%3 and (normalAxis+2)%3. Each link stores
// (other face index + 1) * 4 + its entry edge, or zero for a reflecting seam.
namespace diffusion {
constexpr unsigned MATERIAL=9;
enum Profile : unsigned { Snow=1, Powder=2, Packed=3, Ice=4, Wax=5, Mineral=6, Authored=7 };
// The low byte of the chart key is the built-in profile or includes
// the red scale of a custom profile. The latter uses the complete key.
// See api/DiffusionProfile.java for the matching quad encoder.
constexpr unsigned FirstScale=7, FirstCustom=FirstScale<<2;
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
#define SG_DIFFUSION_HD __host__ __device__
#else
#define SG_DIFFUSION_HD
#endif
struct Encoded {
    unsigned key;
    SG_DIFFUSION_HD unsigned scale(int channel) const { return (key>>(2+channel*6))&63u; }
    SG_DIFFUSION_HD unsigned weight() const { return (key>>20)|((key&2u)<<3); }

    SG_DIFFUSION_HD bool active() const {
        return weight() && scale(0)>=FirstScale && scale(1)>=FirstScale && scale(2)>=FirstScale;
    }
};
struct Face {
    float low[3], size[2];
    unsigned normal, profile, instance, quad;
    unsigned neighbour[4];
    unsigned opposite; // one-based match in a closed, mirror-symmetric shell
    float radiusRow;   // interpolated layer of the shared ice radius model, zero for ordinary diffusion
};
struct Atlas {
    const Face* faces;
    const unsigned* slots;  // open addressing by (instance, quad), 1-based indices
    unsigned mask;
};
SG_DIFFUSION_HD inline unsigned hash(unsigned id,unsigned q) {
    unsigned a=id*0x9e3779b9u ^ q*0x85ebca6bu;
    a=(a^(a>>16))*0x7feb352du;
    return a^(a>>15);
}
#undef SG_DIFFUSION_HD
} // namespace diffusion
