#pragma once
#include "../optics.cuh"

// A single wavelength has a signed response in linear RGB. Passing it to
// a non-negative reconstruction filter can shift the mean of an entire
// image. Encode both light and albedo guides, then invert before metering,
// bloom, weather and programmable grading. Do not change the path weights.
namespace reconstruction {
enum class Space : unsigned { Rgb, StandardObserver, CustomSensor };
SG Space space(int flags,graphics::Mask stages) {
    if(!(flags&SPECTRAL_WALK)) return Space::Rgb;
    return (stages&(1u<<graphics::Sensor))?Space::CustomSensor:Space::StandardObserver;
}

// Each standard row is the nearest row of the identity projected onto
// the neutral plane (sum = 1) inside every half-space m.rgb >= .0002
// for unit-sum monochromatic and RGB inputs. Convexity covers every
// interpolated wavelength and every non-negative mixture. The test in
// tests/native/reconstruction.cpp derives the coefficients independently.
// A custom detector may return any XYZ triplet. Use equal-white XYZ with
// .0002 leakage from each other axis as a roundoff margin instead.
SG V encode(Space s,V c) {
    if(s==Space::StandardObserver)
        return vec(0.519911170f*c.x + 0.370886650f*c.y + 0.109202180f*c.z,
                   0.110636770f*c.x + 0.793891710f*c.y + 0.095471520f*c.z,
                   0.024582190f*c.x + 0.110635550f*c.y + 0.864782260f*c.z);
    if(s==Space::CustomSensor)
        return vec(0.496777461f*c.x + 0.339062691f*c.y + 0.164159849f*c.z,
                   0.256246438f*c.x + 0.677953200f*c.y + 0.065800362f*c.z,
                   0.023428685f*c.x + 0.113143540f*c.y + 0.863427776f*c.z);
    return c;
}
SG V decode(Space s,V c) {
    if(s==Space::StandardObserver)
        return vec(2.138904125f*c.x - 0.976628884f*c.y - 0.162275240f*c.z,
                   -0.295309414f*c.x + 1.414138805f*c.y - 0.118829391f*c.z,
                   -0.023019931f*c.x - 0.153155718f*c.y + 1.176175649f*c.z);
    if(s==Space::CustomSensor)
        return vec(2.691073566f*c.x - 1.276728509f*c.y - 0.414345057f*c.z,
                   -1.023071536f*c.x + 1.979406502f*c.y + 0.043665034f*c.z,
                   0.061042305f*c.x - 0.224737951f*c.y + 1.163695646f*c.z);
    return c;
}
} // namespace reconstruction
