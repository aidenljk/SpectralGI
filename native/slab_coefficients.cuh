#pragma once
#include "diffusion.cuh"
#include "glacier_data.h"

// A finite-thickness branch of the spatial lobe. The texture and
// pigment already encode the observed remittance. Use the two-flux
// solution only to partition escaping energy between the two sides.
namespace diffusion {
SG SlabCoefficients coefficients(unsigned profile,float nm) {
    if(profile==Snow || profile==Powder) {
        // Perovich, 19 cm snowpack. Smooth interpolation between the
        // measured 470 nm minimum and 875 nm infrared attenuation.
        const float t=(nm-470.f)/405.f;
        return {5.f+30.f*t*t,144.f};
    }
    const float u=clampf(nm-360.f,0.f,340.f);
    const int i=min(int(u),339);
    const SlabCoefficients* table=glacier[profile==Ice?1:0];
    const auto a=table[i],b=table[i+1];
    return {a.attenuation+(b.attenuation-a.attenuation)*(u-i),
            a.scattering+(b.scattering-a.scattering)*(u-i)};
}

// T / (R+T) = 1 / (1 + S sinh(gamma d) / gamma). The negative
// exponential form also handles optically thick sheets without overflow.
SG float transmittedFraction(SlabCoefficients c,float thickness) {
    const float t=expf(-c.attenuation*thickness);
    const float a=2.f*c.attenuation*t;
    return a/(a+c.scattering*(1.f-t*t));
}
SG float partition(unsigned profile,float depth,SlabCoefficients c) {
    // A fraction of the original diffuse response stays local. Transfer
    // the desired mass from the spatial part only.
    return sat(transmittedFraction(c,depth)/model(profile).strength);
}
SG float partition(unsigned profile,float depth,float nm) {
    return partition(profile,depth,coefficients(profile,nm));
}

} // namespace diffusion
